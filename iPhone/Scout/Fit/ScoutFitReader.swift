// SPDX-License-Identifier: MIT
import Foundation

/// One parsed FIT `record` message relevant to Scout draft extraction.
struct ParsedFitRecord: Equatable, Sendable {
    var unixMs: Int64
    var lat: Double?
    var lon: Double?
    var poiType: Int
    var poiDetail: Int
}

enum FitReadError: LocalizedError {
    case invalidHeader
    case notFit
    case truncated
    case crcMismatch

    var errorDescription: String? {
        switch self {
        case .invalidHeader: "Invalid FIT header."
        case .notFit: "Not a FIT file."
        case .truncated: "Truncated FIT file."
        case .crcMismatch: "FIT CRC mismatch."
        }
    }
}

/// Minimal binary FIT reader matching `ScoutFitWriter` and standard Garmin/Karoo FITs
/// carrying the `poi_type` / `poi_detail` developer fields (`DATA-FORMAT.md`).
enum ScoutFitReader {
    private static let msgRecord = 20
    private static let msgFieldDescription = 206
    private static let semiToDeg = 180.0 / Double(Int64(1) << 31)

    static func readFile(_ url: URL) throws -> [ParsedFitRecord] {
        let data = try Data(contentsOf: url)
        return try readBytes([UInt8](data))
    }

    static func readBytes(_ bytes: [UInt8]) throws -> [ParsedFitRecord] {
        guard bytes.count >= 14 else { throw FitReadError.invalidHeader }
        let headerSize = Int(bytes[0])
        guard headerSize >= 12, headerSize + 2 <= bytes.count else { throw FitReadError.invalidHeader }
        guard bytes[8] == UInt8(ascii: "."),
              bytes[9] == UInt8(ascii: "F"),
              bytes[10] == UInt8(ascii: "I"),
              bytes[11] == UInt8(ascii: "T")
        else { throw FitReadError.notFit }

        let dataSize = Int(readU32Le(bytes, 4))
        let dataEnd = headerSize + dataSize
        guard dataSize >= 0, dataEnd + 2 <= bytes.count else { throw FitReadError.truncated }

        let expectedCrc = readU16Le(bytes, dataEnd)
        let computedCrc = FitCrc.crc16(bytes, start: 0, end: dataEnd)
        guard expectedCrc == computedCrc else { throw FitReadError.crcMismatch }

        var definitions: [Int: MsgDef] = [:]
        var devFieldNames: [DevKey: String] = [:]
        var records: [ParsedFitRecord] = []
        var lastTimestampFit: Int64 = 0

        var pos = headerSize
        while pos < dataEnd {
            let header = Int(bytes[pos])
            pos += 1
            let isCompressedTs = (header & 0x80) != 0
            if !isCompressedTs && (header & 0x40) != 0 {
                let hasDev = (header & 0x20) != 0
                let localType = header & 0x0F
                if pos + 5 > dataEnd { break }
                pos += 1 // reserved
                let bigEndian = bytes[pos] == 1
                pos += 1
                let globalNum = readU16(bytes, pos, bigEndian: bigEndian)
                pos += 2
                let numFields = Int(bytes[pos])
                pos += 1
                var fields: [FieldDef] = []
                fields.reserveCapacity(numFields)
                for _ in 0..<numFields {
                    if pos + 3 > dataEnd { break }
                    fields.append(FieldDef(
                        num: Int(bytes[pos]),
                        size: Int(bytes[pos + 1]),
                        baseType: Int(bytes[pos + 2])
                    ))
                    pos += 3
                }
                var devFields: [DevFieldDef] = []
                if hasDev && pos < dataEnd {
                    let numDev = Int(bytes[pos])
                    pos += 1
                    devFields.reserveCapacity(numDev)
                    for _ in 0..<numDev {
                        if pos + 3 > dataEnd { break }
                        devFields.append(DevFieldDef(
                            fieldNum: Int(bytes[pos]),
                            size: Int(bytes[pos + 1]),
                            devDataIdx: Int(bytes[pos + 2])
                        ))
                        pos += 3
                    }
                }
                definitions[localType] = MsgDef(
                    globalNum: globalNum,
                    bigEndian: bigEndian,
                    fields: fields,
                    devFields: devFields
                )
            } else {
                let localType = isCompressedTs ? ((header >> 5) & 0x03) : (header & 0x0F)
                guard let def = definitions[localType] else { break }
                let msgSize = def.fields.reduce(0) { $0 + $1.size } + def.devFields.reduce(0) { $0 + $1.size }
                if pos + msgSize > dataEnd { break }

                switch def.globalNum {
                case msgFieldDescription:
                    var devIdx = -1
                    var fieldNum = -1
                    var name = ""
                    var cursor = pos
                    for f in def.fields {
                        switch f.num {
                        case 0: if f.size >= 1 { devIdx = Int(bytes[cursor]) }
                        case 1: if f.size >= 1 { fieldNum = Int(bytes[cursor]) }
                        case 3: name = readNullTerminatedString(bytes, offset: cursor, size: f.size)
                        default: break
                        }
                        cursor += f.size
                    }
                    if devIdx >= 0 && fieldNum >= 0 && !name.isEmpty {
                        devFieldNames[DevKey(devIdx: devIdx, fieldNum: fieldNum)] = name
                    }

                case msgRecord:
                    var tsFit: Int64?
                    var latSemi: Int32?
                    var lonSemi: Int32?
                    var poiType = 0
                    var poiDetail = 0
                    var cursor = pos
                    for f in def.fields {
                        switch f.num {
                        case 253 where f.size == 4:
                            let v = readU32(bytes, cursor, bigEndian: def.bigEndian)
                            if v != 0xFFFF_FFFF { tsFit = Int64(v) }
                        case 0 where f.size == 4:
                            let v = readI32(bytes, cursor, bigEndian: def.bigEndian)
                            if v != ScoutSample.positionInvalid { latSemi = v }
                        case 1 where f.size == 4:
                            let v = readI32(bytes, cursor, bigEndian: def.bigEndian)
                            if v != ScoutSample.positionInvalid { lonSemi = v }
                        default:
                            break
                        }
                        cursor += f.size
                    }
                    for df in def.devFields {
                        let name = devFieldNames[DevKey(devIdx: df.devDataIdx, fieldNum: df.fieldNum)]
                        if df.size >= 1 {
                            let v = Int(bytes[cursor])
                            if v != 0xFF {
                                if name == "poi_type" { poiType = v }
                                else if name == "poi_detail" { poiDetail = v }
                            }
                        }
                        cursor += df.size
                    }
                    let resolvedTs: Int64
                    if let tsFit {
                        lastTimestampFit = tsFit
                        resolvedTs = tsFit
                    } else if isCompressedTs {
                        let offset = Int64(header & 0x1F)
                        let base = lastTimestampFit & ~Int64(0x1F)
                        let candidate = offset >= (lastTimestampFit & 0x1F) ? (base + offset) : (base + 32 + offset)
                        lastTimestampFit = candidate
                        resolvedTs = candidate
                    } else {
                        resolvedTs = lastTimestampFit
                    }
                    records.append(ParsedFitRecord(
                        unixMs: (resolvedTs + ScoutSample.fitEpochOffsetS) * 1000,
                        lat: latSemi.map { Double($0) * semiToDeg },
                        lon: lonSemi.map { Double($0) * semiToDeg },
                        poiType: poiType,
                        poiDetail: poiDetail
                    ))

                default:
                    break
                }
                pos += msgSize
            }
        }
        return records
    }

    private struct DevKey: Hashable {
        var devIdx: Int
        var fieldNum: Int
    }

    private struct FieldDef {
        var num: Int
        var size: Int
        var baseType: Int
    }

    private struct DevFieldDef {
        var fieldNum: Int
        var size: Int
        var devDataIdx: Int
    }

    private struct MsgDef {
        var globalNum: Int
        var bigEndian: Bool
        var fields: [FieldDef]
        var devFields: [DevFieldDef]
    }

    private static func readU16Le(_ b: [UInt8], _ o: Int) -> Int {
        Int(b[o]) | (Int(b[o + 1]) << 8)
    }

    private static func readU16(_ b: [UInt8], _ o: Int, bigEndian: Bool) -> Int {
        bigEndian ? ((Int(b[o]) << 8) | Int(b[o + 1])) : readU16Le(b, o)
    }

    private static func readU32Le(_ b: [UInt8], _ o: Int) -> UInt32 {
        UInt32(b[o])
            | (UInt32(b[o + 1]) << 8)
            | (UInt32(b[o + 2]) << 16)
            | (UInt32(b[o + 3]) << 24)
    }

    private static func readU32(_ b: [UInt8], _ o: Int, bigEndian: Bool) -> UInt32 {
        if bigEndian {
            return (UInt32(b[o]) << 24)
                | (UInt32(b[o + 1]) << 16)
                | (UInt32(b[o + 2]) << 8)
                | UInt32(b[o + 3])
        }
        return readU32Le(b, o)
    }

    private static func readI32(_ b: [UInt8], _ o: Int, bigEndian: Bool) -> Int32 {
        Int32(bitPattern: readU32(b, o, bigEndian: bigEndian))
    }

    private static func readNullTerminatedString(_ b: [UInt8], offset: Int, size: Int) -> String {
        var len = 0
        while len < size && b[offset + len] != 0 { len += 1 }
        return (String(bytes: b[offset..<(offset + len)], encoding: .utf8) ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }
}
