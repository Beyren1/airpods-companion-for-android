import Foundation

public enum Handoff {
    public static func confirmed(_ hash: String, in pods: [LinkPods], seen: Date, after request: Date, here: Bool) -> Bool {
        seen > request && pods.contains { $0.hash == hash && $0.here == here }
    }

    public static func destination(_ names: [String], last: String?) -> Int? {
        guard let last else { return names.count == 1 ? 0 : nil }
        guard names.filter({ $0 == last }).count == 1 else { return nil }
        return names.firstIndex(of: last)
    }
}
