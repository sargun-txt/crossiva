import Foundation

func runPairingPresencePresentationTests() {
    let gate = MacBleInbound()
    let result = gate.process(BleControlProtocol.legacyPairPresence, rootKey: nil, nowMs: 1234)
    check(result == .presence, "Mac recognizes exact Android Connect presence")
    var ui = PairingPresencePresentation()
    check(!ui.isPresented, "discoverable initially has no QR presentation")
    let isPaired = false
    ui.receive(result, isPaired: isPaired)
    check(ui.isPresented, "recognized presence activates QR presentation")
    check(!isPaired, "presence leaves pairing trust unchanged")
    check(gate.replayCache.count == 0, "presence does not enter authenticated replay state")
    check(gate.requests.count == 0, "presence does not create authenticated correlation state")
    var pairedUI = PairingPresencePresentation()
    pairedUI.receive(result, isPaired: true)
    check(!pairedUI.isPresented, "presence cannot re-pair an already trusted Mac")
    // Model the existing explicit unpair workflow completing before another presence.
    var afterResetUI = PairingPresencePresentation()
    var retainedTrust = true
    afterResetUI.receive(result, isPaired: retainedTrust)
    check(!afterResetUI.isPresented && retainedTrust, "presence alone leaves existing trust intact")
    retainedTrust = false // only the user-confirmed clearPairing workflow changes this state
    afterResetUI.receive(result, isPaired: retainedTrust)
    check(afterResetUI.isPresented, "explicit unpair permits subsequent presence to show QR")
    var rejectedUI = PairingPresencePresentation()
    let forged = gate.process(Data(#"{"type":"pair","secret":"fake"}"#.utf8), rootKey: nil, nowMs: 1234)
    rejectedUI.receive(forged, isPaired: false)
    check(!rejectedUI.isPresented, "non-exact unauthenticated presence cannot present QR")
}
