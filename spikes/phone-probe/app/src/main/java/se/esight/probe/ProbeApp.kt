package se.esight.probe

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.util.Date
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Crash-proof logging:
 * - a Kotlin/Java crash is written to logs/crash_<time>.txt before the process dies;
 * - on the next start, Android's own record of why the app last ended (native crash in the
 *   model runtime, ANR, killed by the system for memory or battery, user stop) is saved to
 *   logs/exit_<time>.txt, with the native tombstone or ANR trace when Android keeps one.
 * [LogDump] zips all of it with the app's logcat for sharing.
 */
class ProbeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            val sw = StringWriter()
            e.printStackTrace(PrintWriter(sw))
            val now = ProbeLog.utcFormat().format(Date())
            ProbeLog.writeNow(this, "crash_${stamp()}.txt",
                "$now CRASH in thread ${thread.name}\n${Build.MODEL} Android ${Build.VERSION.RELEASE}\n$sw\n")
            previous?.uncaughtException(thread, e)
        }
        Thread({
            ProbeLog.prune(this)
            val abnormal = saveExitReasons(this)
            if (abnormal > 0) {
                // The app died badly last time: keep a dump in Download/E-sight without being asked.
                try {
                    val where = LogDump.saveToDownloads(this, LogDump.build(this, saveExits = false))
                    ProbeState.notice.value = "Last run ended with a crash or kill. Logs saved to $where"
                } catch (_: Throwable) {}
            }
        }, "exit-reasons").start()
    }

    companion object {
        private fun stamp() = ProbeLog.utcFormat().format(Date()).replace(":", "").replace("-", "").replace(".", "_")

        /**
         * Save exit records we haven't saved yet (Android keeps the last few per app).
         * Returns how many of them were abnormal (crash, ANR, killed by the system).
         */
        fun saveExitReasons(context: Context): Int {
            try {
                val am = context.getSystemService(ActivityManager::class.java)
                val prefs = context.getSharedPreferences("probe", Context.MODE_PRIVATE)
                val lastSeen = prefs.getLong("lastExitTs", 0L)
                val infos = am.getHistoricalProcessExitReasons(context.packageName, 0, 16)
                    .filter { it.timestamp > lastSeen }.sortedBy { it.timestamp }
                if (infos.isEmpty()) return 0
                val fmt = ProbeLog.utcFormat()
                val sb = StringBuilder()
                for (i in infos) {
                    sb.append("${fmt.format(Date(i.timestamp))} EXIT reason=${reasonName(i.reason)} status=${i.status} ")
                        .append("importance=${i.importance} pss_kb=${i.pss} rss_kb=${i.rss}\n")
                        .append("  description: ${i.description}\n")
                    if (i.reason == ApplicationExitInfo.REASON_CRASH_NATIVE || i.reason == ApplicationExitInfo.REASON_ANR) {
                        try {
                            i.traceInputStream?.use { ins ->
                                val bytes = ins.readBytes()
                                val f = File(ProbeLog.logDir(context), "trace_${i.timestamp}_${reasonName(i.reason)}.bin")
                                f.writeBytes(bytes)
                                sb.append("  trace saved: ${f.name} (${bytes.size} bytes")
                                    .append(if (i.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) ", tombstone protobuf)\n" else ", text)\n")
                            }
                        } catch (t: Throwable) {
                            sb.append("  trace not readable: ${t.message}\n")
                        }
                    }
                }
                ProbeLog.writeNow(context, "exit_reasons.txt", sb.toString())
                prefs.edit().putLong("lastExitTs", infos.last().timestamp).apply()
                return infos.count { it.reason in ABNORMAL }
            } catch (_: Throwable) {
                return 0
            }
        }

        private val ABNORMAL = setOf(
            ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR,
            ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE, ApplicationExitInfo.REASON_FREEZER,
        )

        fun reasonName(r: Int) = when (r) {
            ApplicationExitInfo.REASON_ANR -> "ANR"
            ApplicationExitInfo.REASON_CRASH -> "CRASH_JAVA"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
            ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
            ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
            ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
            ApplicationExitInfo.REASON_OTHER -> "OTHER"
            ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "PACKAGE_STATE_CHANGE"
            ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
            ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
            ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
            else -> "UNKNOWN($r)"
        }
    }
}

/**
 * Log dump: esight-logs-phone-<UTC time>.zip with every log, exit record and the app's logcat.
 * Saved to the shared Download/E-sight folder (MediaStore, no storage permission needed), so it
 * shows up in My Files and over USB, and can also be shared directly.
 */
object LogDump {
    const val FOLDER = "E-sight"

    /** "0.12-spike (12) abc1234 ci#45": version, version code, commit and who built it. */
    fun buildLabel(context: Context): String {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        return "${pi.versionName} (${pi.longVersionCode}) ${BuildConfig.GIT_SHA} ${BuildConfig.BUILT_BY}"
    }

    fun build(context: Context, saveExits: Boolean = true): File {
        if (saveExits) ProbeApp.saveExitReasons(context)
        val stamp = ProbeLog.utcFormat().format(Date()).replace(":", "").replace("-", "").replace(".", "_")
        val dir = File(context.cacheDir, "dumps").also { it.mkdirs(); it.listFiles()?.forEach { f -> f.delete() } }
        // The version and commit are in the name, so the build is clear without opening the zip.
        val ver = context.packageManager.getPackageInfo(context.packageName, 0).versionName?.removeSuffix("-spike") ?: "x"
        val zip = File(dir, "esight-logs-phone-v$ver-${BuildConfig.GIT_SHA}-$stamp.zip")
        ZipOutputStream(zip.outputStream()).use { z ->
            for (f in ProbeLog.allLogs(context)) {
                z.putNextEntry(ZipEntry(f.name)); f.inputStream().use { it.copyTo(z) }; z.closeEntry()
            }
            try {
                // Apps can read their own logcat lines, also from an earlier process that crashed, while the buffer holds them.
                val p = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-v", "UTC", "-v", "year")
                    .redirectErrorStream(true).start()
                z.putNextEntry(ZipEntry("logcat_app.txt"))
                p.inputStream.use { it.copyTo(z) }
                z.closeEntry()
            } catch (_: Throwable) {}
            z.putNextEntry(ZipEntry("device.txt"))
            z.write(("${Build.MANUFACTURER} ${Build.MODEL} Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n" +
                "Build ${Build.DISPLAY}\nApp ${buildLabel(context)}\n").toByteArray())
            z.closeEntry()
        }
        return zip
    }

    /** Copy [zip] to Download/E-sight/ and return the path as My Files shows it. */
    fun saveToDownloads(context: Context, zip: File): String {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, zip.name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create the file in Download/$FOLDER")
        try {
            resolver.openOutputStream(uri)!!.use { out -> zip.inputStream().use { it.copyTo(out) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
        return "Download/$FOLDER/${zip.name}"
    }

    fun share(context: Context, zip: File) {
        val uri = FileProvider.getUriForFile(context, "se.esight.probe.files", zip)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, zip.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, "Send E-sight logs").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
