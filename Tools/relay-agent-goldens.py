#!/usr/bin/env python3
"""Golden outputs of the observation text, receipts and SIDEWAYS lines from iOS's own Swift code.

    Tools/relay-agent-goldens.py [--ios ~/Developer/relay-calls-integration/ios-device]

Reads (never edits) iOS's RelayAgentBrowser sources: Vendor/PageSnapshot.swift as is, the executor's `receipt`
function and AgentPage's SIDEWAYS formatting (cut out of their files), compiles them with swiftc for the Mac and runs
them over relay-agent/src/test/resources/golden/fixtures.json. Writes expected.json next to it; the JVM test
GoldenTest compares the Java port with it (docs/relay/AGENT-BROWSER.md §8, "Golden tests").
"""
import argparse, os, re, shutil, subprocess, sys, tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
GOLDEN = os.path.join(HERE, "..", "relay-agent", "src", "test", "resources", "golden")

MAIN = r'''
import Foundation

func receiptOf(before: PageSnapshot, after: PageSnapshot, action: String) -> String {
    return Receipts.receipt(before: before, after: after, action: action)
}

let data = try! Data(contentsOf: URL(fileURLWithPath: CommandLine.arguments[1]))
let root = try! JSONSerialization.jsonObject(with: data) as! [String: Any]
let snaps = root["snapshots"] as! [String: Any]
func snap(_ name: String) -> PageSnapshot { PageSnapshot.from(json: snaps[name])! }
var descriptions: [String] = []
for c in root["descriptions"] as! [[String: Any]] {
    let refs = (c["previousRefs"] as? [String]).map { Set($0) }
    descriptions.append(snap(c["snapshot"] as! String).modelDescription(maxTextChars: c["maxText"] as! Int, maxElements: c["maxElements"] as! Int, previousRefs: refs))
}
var receipts: [String] = []
for c in root["receipts"] as! [[String: Any]] {
    receipts.append(receiptOf(before: snap(c["before"] as! String), after: snap(c["after"] as! String), action: c["action"] as! String))
}
var sideways: [String] = []
for list in root["sideways"] as! [[[String: Any]]] {
    sideways.append(Sideways.note(list))
}
var human: [String] = []
for e in snap("shop").elements { human.append(e.humanLabel) }
let out: [String: Any] = ["descriptions": descriptions, "receipts": receipts, "sideways": sideways, "humanLabels": human]
let json = try! JSONSerialization.data(withJSONObject: out, options: [.prettyPrinted, .sortedKeys])
FileManager.default.createFile(atPath: CommandLine.arguments[2], contents: json)
'''


def cut(source, start_pattern):
    """The text of the Swift declaration that starts at start_pattern, through its matching closing brace."""
    m = re.search(start_pattern, source)
    if not m:
        raise SystemExit("not found: " + start_pattern)
    i = source.index("{", m.end() - 1)
    depth = 0
    for j in range(i, len(source)):
        if source[j] == "{":
            depth += 1
        elif source[j] == "}":
            depth -= 1
            if depth == 0:
                return source[m.start():j + 1]
    raise SystemExit("unbalanced: " + start_pattern)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--ios", default=os.path.expanduser("~/Developer/relay-calls-integration/ios-device"))
    a = ap.parse_args()
    src = os.path.join(a.ios, "submodules/RelayAgentBrowser/Sources/RelayAgentBrowser")
    executor = open(os.path.join(src, "AgentBrowserExecutor.swift")).read()
    page = open(os.path.join(src, "AgentPage.swift")).read()
    receipt = cut(executor, r"static func receipt\(before: PageSnapshot")
    # AgentPage.sidewaysNote: the list's formatting, after the page call.
    body = cut(page, r"public func sidewaysNote\(elementCount count: Int\) async -> String\?")
    body = body[body.index("let parts = list.map"):body.rindex("}")]
    tmp = tempfile.mkdtemp(prefix="relay-goldens-")
    try:
        shutil.copy(os.path.join(src, "Vendor", "PageSnapshot.swift"), tmp)
        with open(os.path.join(tmp, "Extracted.swift"), "w") as f:
            f.write("import Foundation\n\nenum Receipts {\n" + receipt + "\n}\n\n")
            f.write("enum Sideways {\n    static func note(_ list: [[String: Any]]) -> String {\n        " + body + "\n    }\n}\n")
        with open(os.path.join(tmp, "main.swift"), "w") as f:
            f.write(MAIN)
        binary = os.path.join(tmp, "goldens")
        subprocess.run(["xcrun", "swiftc", "-O", "-o", binary, os.path.join(tmp, "PageSnapshot.swift"),
                        os.path.join(tmp, "Extracted.swift"), os.path.join(tmp, "main.swift")], check=True)
        out = os.path.join(GOLDEN, "expected.json")
        subprocess.run([binary, os.path.join(GOLDEN, "fixtures.json"), out], check=True)
        print("wrote", os.path.abspath(out))
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
