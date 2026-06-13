import CoreNFC
import Foundation

/// Converts NDEF messages to/from the JSON record shape used by the Capacitor bridge.
/// Tag-family agnostic — NFC-A and NFC-V both use the same NDEF record format.
enum NdefJsonBridge {
    static func recordsToJson(_ message: NFCNDEFMessage?) -> [[String: Any]] {
        guard let message else {
            return []
        }
        return message.records.map { recordToJson($0) }
    }

    static func messageFromJson(_ records: [[String: Any]]) throws -> NFCNDEFMessage {
        if records.isEmpty {
            return clearedNdefMessage()
        }
        let ndefRecords = try records.map { try recordFromJson($0) }
        return NFCNDEFMessage(records: ndefRecords)
    }

    private static func clearedNdefMessage() -> NFCNDEFMessage {
        NFCNDEFMessage(
            records: [
                NFCNDEFPayload(
                    format: .empty,
                    type: Data(),
                    identifier: Data(),
                    payload: Data()
                ),
            ]
        )
    }

    private static func recordToJson(_ record: NFCNDEFPayload) -> [String: Any] {
        [
            "tnf": Int(record.typeNameFormat.rawValue),
            "type": Array(record.type).map { Int($0) },
            "id": Array(record.identifier).map { Int($0) },
            "payload": Array(record.payload).map { Int($0) },
        ]
    }

    private static func recordFromJson(_ json: [String: Any]) throws -> NFCNDEFPayload {
        let tnf = UInt8(truncatingIfNeeded: json["tnf"] as? Int ?? NFCTypeNameFormat.media.rawValue)
        let type = Data((json["type"] as? [Int] ?? []).map { UInt8(truncatingIfNeeded: $0) })
        let id = Data((json["id"] as? [Int] ?? []).map { UInt8(truncatingIfNeeded: $0) })
        let payload = Data((json["payload"] as? [Int] ?? []).map { UInt8(truncatingIfNeeded: $0) })
        return NFCNDEFPayload(
            format: NFCTypeNameFormat(rawValue: tnf) ?? .media,
            type: type,
            identifier: id,
            payload: payload
        )
    }
}
