import Foundation

func runEndpointAdvertisementTests() {
    check(EndpointAdvertisementPolicy.port(isReady: false, boundPort: nil) == nil, "no endpoint before bind")
    check(EndpointAdvertisementPolicy.port(isReady: false, boundPort: 8765) == nil, "never publish provisional fallback")
    check(EndpointAdvertisementPolicy.port(isReady: false, boundPort: 63423) == nil, "bound but not ready is not published")
    check(EndpointAdvertisementPolicy.port(isReady: true, boundPort: 63423) == 63423, "publish actual dynamic port")
    check(EndpointAdvertisementPolicy.port(isReady: true, boundPort: 49152) == 49152, "publish changed dynamic port after restart")
    check(EndpointAdvertisementPolicy.port(isReady: true, boundPort: 0) == nil, "zero is not an endpoint")
    check(EndpointAdvertisementPolicy.port(isReady: true, boundPort: nil) == nil, "ready without bound port is not an endpoint")
}
