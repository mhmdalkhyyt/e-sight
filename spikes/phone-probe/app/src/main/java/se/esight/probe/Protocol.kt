package se.esight.probe

// The detection-link encoder/decoder moved to the shared core (kotlin/core, se.esight.core.Protocol),
// so the phone and the PC runner send identical bytes. These aliases keep the app's names.
typealias WireTarget = se.esight.core.WireTarget
typealias PiStatus = se.esight.core.PiStatus
typealias Protocol = se.esight.core.Protocol
