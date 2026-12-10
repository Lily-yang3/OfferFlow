import AVFAudio
import CryptoKit
import Darwin
import Dispatch
import Foundation
import Speech

struct NativeAsrFailure: Error {
    let code: Int32
}

struct Probe: Encodable {
    let schemaVersion = "offerflow-native-asr/1"
    let operation = "probe"
    let locale = "zh_CN"
    let installed: Bool
}

struct NativeSegment: Encodable, Sendable {
    let text: String
    let startSeconds: Double
    let durationSeconds: Double
}

struct NativeObservation: Encodable {
    let schemaVersion = "offerflow-native-asr/1"
    let operation = "transcribe"
    let provider = "apple-speech-transcriber-on-device"
    let locale = "zh_CN"
    let modelRevisionExposed = false
    let remoteProviderInvoked = false
    let assetInstallationRequested = false
    let microphoneUsed = false
    let osVersion: String
    let inputSha256: String
    let inputBytes: Int
    let inputFrames: Int64
    let sampleRateHz: Double
    let inputDurationSeconds: Double
    let analysisElapsedMs: Int
    let segments: [NativeSegment]
    let transcript: String
}

func emit<T: Encodable>(_ value: T) throws {
    let encoder = JSONEncoder()
    encoder.outputFormatting = [.sortedKeys]
    encoder.keyEncodingStrategy = .convertToSnakeCase
    let bytes = try encoder.encode(value)
    guard bytes.count < 65536 else { throw NativeAsrFailure(code: 67) }
    FileHandle.standardOutput.write(bytes)
    FileHandle.standardOutput.write(Data("\n".utf8))
}

func digest(_ bytes: Data) -> String {
    SHA256.hash(data: bytes).map { String(format: "%02x", $0) }.joined()
}

func run() async throws {
    let args = CommandLine.arguments
    guard args.count == 3 || args.count == 5,
          let parent = Int32(args.last!), parent > 1, getppid() == parent else {
        throw NativeAsrFailure(code: 64)
    }
    let deadline = ProcessInfo.processInfo.systemUptime + (args[1] == "probe" ? 5 : 20)
    let watchdog = DispatchSource.makeTimerSource(queue: .global())
    watchdog.schedule(deadline: .now(), repeating: .milliseconds(100))
    watchdog.setEventHandler {
        if getppid() != parent { exit(69) }
        if ProcessInfo.processInfo.systemUptime >= deadline { exit(68) }
    }
    watchdog.resume()
    defer { watchdog.cancel() }
    guard #available(macOS 26.0, *) else { throw NativeAsrFailure(code: 66) }
    let locales = await SpeechTranscriber.installedLocales
    let chinese = locales.first { $0.identifier.replacingOccurrences(of: "-", with: "_") == "zh_CN" }
    if args[1] == "probe", args.count == 3 {
        try emit(Probe(installed: chinese != nil))
        return
    }
    guard args[1] == "transcribe", args.count == 5,
          args[3].count == 64, args[3].allSatisfy({ "0123456789abcdef".contains($0) }) else {
        throw NativeAsrFailure(code: 64)
    }
    guard let locale = chinese else { throw NativeAsrFailure(code: 66) }
    let url = URL(fileURLWithPath: args[2])
    let properties = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
    guard properties.isRegularFile == true, properties.isSymbolicLink != true,
          let size = properties.fileSize, size > 0, size <= 2097152 else {
        throw NativeAsrFailure(code: 65)
    }
    let before = try Data(contentsOf: url)
    guard before.count == size, digest(before) == args[3] else { throw NativeAsrFailure(code: 69) }
    let file = try AVAudioFile(forReading: url)
    guard file.fileFormat.commonFormat == .pcmFormatInt16, file.processingFormat.channelCount == 1,
          file.processingFormat.sampleRate == 16000, file.length > 0,
          Double(file.length) / file.processingFormat.sampleRate <= 60 else {
        throw NativeAsrFailure(code: 65)
    }
    let durationSeconds = Double(file.length) / file.processingFormat.sampleRate
    let transcriber = SpeechTranscriber(locale: locale, preset: .transcription)
    let analyzer = SpeechAnalyzer(modules: [transcriber])
    let results = Task { () throws -> [NativeSegment] in
        var segments: [NativeSegment] = []
        var units = 0
        for try await result in transcriber.results {
            guard result.isFinal else { continue }
            let text = String(result.text.characters)
            let start = result.range.start.seconds, duration = result.range.duration.seconds
            units += text.utf16.count
            guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                  text.utf16.count <= 1000, units <= 8000, segments.count < 32,
                  start.isFinite, duration.isFinite, start >= 0, duration > 0,
                  start + duration <= durationSeconds + 0.001 else {
                throw NativeAsrFailure(code: 67)
            }
            segments.append(NativeSegment(text: text, startSeconds: start, durationSeconds: duration))
        }
        return segments
    }
    defer { results.cancel() }
    let started = ProcessInfo.processInfo.systemUptime
    guard let last = try await analyzer.analyzeSequence(from: file) else { throw NativeAsrFailure(code: 67) }
    try await analyzer.finalizeAndFinish(through: last)
    let segments = try await results.value
    guard !segments.isEmpty, digest(try Data(contentsOf: url)) == args[3] else { throw NativeAsrFailure(code: 69) }
    try emit(NativeObservation(osVersion: ProcessInfo.processInfo.operatingSystemVersionString,
        inputSha256: args[3], inputBytes: size, inputFrames: file.length,
        sampleRateHz: file.processingFormat.sampleRate,
        inputDurationSeconds: Double(file.length) / file.processingFormat.sampleRate,
        analysisElapsedMs: Int((ProcessInfo.processInfo.systemUptime - started) * 1000),
        segments: segments, transcript: segments.map(\.text).joined(separator: "\n")))
}

do {
    try await run()
} catch let failure as NativeAsrFailure {
    FileHandle.standardError.write(Data("LOCAL_ASR_FAILED\n".utf8))
    exit(failure.code)
} catch {
    FileHandle.standardError.write(Data("LOCAL_ASR_INTERNAL_FAILURE\n".utf8))
    exit(70)
}
