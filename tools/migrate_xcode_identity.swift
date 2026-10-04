#!/usr/bin/env swift
import Foundation

// Explicit, idempotent project-name migration using a parsed property list, never raw pbx text.
let root = URL(fileURLWithPath: FileManager.default.currentDirectoryPath)
let legacyName = "ClipSync"
let currentName = "Crossiva"
let oldProject = root.appendingPathComponent("mac/\(legacyName).xcodeproj")
let newProject = root.appendingPathComponent("mac/\(currentName).xcodeproj")
let project = FileManager.default.fileExists(atPath: oldProject.path) ? oldProject : newProject
let file = project.appendingPathComponent("project.pbxproj")
let original = try PropertyListSerialization.propertyList(from: Data(contentsOf: file), options: [], format: nil)
func migrate(_ value: Any) -> Any {
    if let text = value as? String { return text.replacingOccurrences(of: legacyName, with: currentName) }
    if let array = value as? [Any] { return array.map(migrate) }
    if let dict = value as? [String: Any] { return dict.mapValues(migrate) }
    return value
}
func quote(_ text: String) -> String {
    "\"" + text.replacingOccurrences(of: "\\", with: "\\\\").replacingOccurrences(of: "\"", with: "\\\"").replacingOccurrences(of: "\n", with: "\\n").replacingOccurrences(of: "\r", with: "\\r").replacingOccurrences(of: "\t", with: "\\t") + "\""
}
func encode(_ value: Any, _ level: Int = 0) -> String {
    let indent = String(repeating: "\t", count: level)
    if let dict = value as? [String: Any] {
        return "{\n" + dict.keys.sorted().map { indent + "\t" + quote($0) + " = " + encode(dict[$0]!, level + 1) + ";\n" }.joined() + indent + "}"
    }
    if let array = value as? [Any] {
        return "(\n" + array.map { indent + "\t" + encode($0, level + 1) + ",\n" }.joined() + indent + ")"
    }
    return quote(String(describing: value))
}
let migrated = migrate(original)
let bytes = Data(("// !$*UTF8*$!\n" + encode(migrated) + "\n").utf8)
let reread = try PropertyListSerialization.propertyList(from: bytes, options: [], format: nil)
guard NSDictionary(dictionary: migrated as! [String: Any]).isEqual(to: reread as! [String: Any]) else { fatalError("Project roundtrip failed") }
try bytes.write(to: file, options: .atomic)
if project == oldProject { try FileManager.default.moveItem(at: oldProject, to: newProject) }
print("Crossiva project identity migrated; object IDs and parsed settings round-trip verified")
