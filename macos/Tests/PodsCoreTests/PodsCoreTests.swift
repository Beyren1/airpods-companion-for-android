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

    func testPhoneSignalSameBytesAsPhone() {
        // Тот же пример в PcSignalTest.kt и ParserTests.cs.
        XCTAssertEqual(PhoneSignal.androidAddress(0x70F94A9D3392), "70:F9:4A:9D:33:92")
        XCTAssertEqual(PhoneSignal.parseAddress("70-f9-4a-9d-33-92"), 0x70F94A9D3392)
        let hex = PhoneSignal.payload(address: 0x70F94A9D3392, nonce: 0x1234).map { String(format: "%02X", $0) }.joined()
        XCTAssertEqual(hex, "504353570101E5D3F5161234")
    }

    func testLinkMessageSameTextAsPhone() {
        let text = "PCLINK 1 hello 3f9a12c0 pc e5d3f516:1,0a0b0c0d:0 DESKTOP ASUS"
        let message = LinkMessage.parse(text)!
        XCTAssertEqual(message.type, .hello)
        XCTAssertEqual(message.kind, .pc)
        XCTAssertEqual(message.pods, [LinkPods(hash: "e5d3f516", here: true), LinkPods(hash: "0a0b0c0d", here: false)])
        XCTAssertEqual(message.name, "DESKTOP ASUS")
        XCTAssertEqual(message.encode(), text)
        XCTAssertEqual(LinkMessage.hash(of: 0x70F94A9D3392), "e5d3f516")
        XCTAssertNil(LinkMessage.parse("PCLINK 1 jump 1 pc - X"))
        XCTAssertEqual(LinkMessage(type: .hi, id: "1", kind: .phone, pods: [], name: "Pixel 9").encode(), "PCLINK 1 hi 1 phone - Pixel 9")
    }

    func testLinkMessageBatteryModeAndCall() {
        let line = "PCLINK 1 hello 1 phone e5d3f516:1:96:anc,0a0b0c0d:0:80/-/60:- Pixel 9"
        let message = LinkMessage.parse(line)!
        XCTAssertEqual(message.pods, [LinkPods(hash: "e5d3f516", here: true, battery: "96", mode: "anc"),
                                      LinkPods(hash: "0a0b0c0d", here: false, battery: "80/-/60")])
        XCTAssertEqual(message.encode(), line)
        XCTAssertEqual(LinkMessage.parse("PCLINK 1 mode 2 pc e5d3f516:0:-:transparency DESKTOP")?.type, .mode)
        let call = "PCLINK 1 hello 3f9a12c0 pc e5d3f516:2 MacBook Air"
        XCTAssertEqual(LinkMessage.parse(call)?.pods.first, LinkPods(hash: "e5d3f516", here: true, inCall: true))
        XCTAssertEqual(LinkMessage.parse(call)?.encode(), call)
    }
}
