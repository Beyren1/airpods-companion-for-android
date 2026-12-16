import XCTest
import PodsCore

final class PodsCoreTests: XCTestCase {
    func hex(_ s: String) -> [UInt8] {
        let a = Array(s)
        return stride(from: 0, to: a.count, by: 2).map { UInt8(String(a[$0...($0+1)]), radix: 16)! }
    }

    func testAndroidAndWindows() throws {
        let cipher = LinkCipher("ABCDEFGH23456789")
        let packet = hex("000102030405060708090a0bdb7475a081584a9b66b3ef4648c8ca58bc5976dbdaadceccacb6ead1b4fa4b47954247361f37dff858b557e21f47bbdca9f7af3f89")
        XCTAssertNil(cipher.open(packet, now: 1700000061))
        let plain = try XCTUnwrap(cipher.open(packet, now: 1700000000))
        XCTAssertEqual(LinkMessage.parse(plain)?.name, "Pixel 9")
        XCTAssertNil(cipher.open(packet, now: 1700000000))
        XCTAssertEqual(cipher.signSignal(hex("504353570101e5d3f5161234"), now: 1700000000),
                       hex("504353570101e5d3f51612346553f10098ab8551421336e7"))
    }

    func testRejectWrongKeyTamperAndPlaintext() throws {
        let cipher = LinkCipher("ABCDEFGH23456789")
        let packet = try XCTUnwrap(cipher.seal("hello"))
        XCTAssertNil(LinkCipher("other").open(packet))
        var bad = packet
        bad[15] ^= 1
        XCTAssertNil(cipher.open(bad))
        XCTAssertNil(cipher.open(Array("PCLINK 1 release 1 phone 01234567:0 Pixel 9".utf8)))
        XCTAssertEqual(cipher.open(packet), "hello")
    }

    func testRequireFreshExplicitReleaseOfSamePair() {
        let date = Date()
        func released(_ pods: [LinkPods], _ delta: Double = 1) -> Bool {
            Handoff.confirmed("abcd", in: pods, seen: date.addingTimeInterval(delta), after: date, here: false)
        }
        let free = LinkPods(hash: "abcd", here: false)
        XCTAssertFalse(released([]))
        XCTAssertFalse(released([free], -1))
        XCTAssertFalse(released([LinkPods(hash: "other", here: false)]))
        XCTAssertFalse(released([LinkPods(hash: "abcd", here: true)]))
        XCTAssertTrue(released([free]))
    }

    func testNoGuessingDestination() {
        XCTAssertNil(Handoff.destination(["PC", "Pixel"], last: nil))
        XCTAssertNil(Handoff.destination(["PC"], last: "Pixel"))
        XCTAssertNil(Handoff.destination(["PC", "PC"], last: "PC"))
        XCTAssertEqual(Handoff.destination(["PC", "Pixel"], last: "Pixel"), 1)
        XCTAssertEqual(Handoff.destination(["PC"], last: nil), 0)
    }
}
