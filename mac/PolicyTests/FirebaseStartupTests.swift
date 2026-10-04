import Foundation

func runFirebaseStartupTests() {
    let startup = FirebaseStartupSequence()
    var events: [String] = []
    check(!startup.isReady, "Firebase clients unavailable before startup")
    startup.start(configureDefault: {
        check(Thread.isMainThread, "default Firebase configuration runs on main thread")
        events.append("CA-default")
    }, configureRegional: {
        check(events == ["CA-default"], "regional configuration follows Canada default")
        events.append("regional")
    }, prepareClients: {
        check(events == ["CA-default", "regional"], "clients follow all configuration")
        events.append("clients")
    })
    check(startup.isReady, "startup complete before background clients are exposed")
    startup.start(configureDefault: { events.append("duplicate-default") }, configureRegional: { events.append("duplicate-regional") }, prepareClients: { events.append("duplicate-clients") })
    check(events == ["CA-default", "regional", "clients"], "startup idempotent across App/init and AppDelegate")
}
