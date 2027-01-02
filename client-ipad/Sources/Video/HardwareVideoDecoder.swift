import CoreMedia
import CoreVideo
import Foundation
import os
import QuartzCore
import UIKit
import VideoToolbox

/// V5 Hardware VideoToolbox Decoder:
/// - Cached `CMVideoFormatDescription` (rebuilt only on SPS/PPS/VPS change)
/// - Full-Range BT.709 & 10-bit P010 HDR output format support
/// - Automatic `kVTInvalidSessionErr (-12903)` & foreground lifecycle recovery + PLI trigger
/// - Optional `CMSampleBuffer` tap for M6 Native iOS Picture-in-Picture (`AVSampleBufferDisplayLayer`)
final class HardwareVideoDecoder {
    private var session: VTDecompressionSession?
    private var formatDesc: CMVideoFormatDescription?
    private var inputFormat: DecoderInputFormat?
    private var activeFullRange: Bool = true
    private var activeHdr10: Bool = false
    private var activeYuv444: Bool = false

    private var parameters: VideoAccessUnit.Headers?
    private var needsSampleSync = true
    private let inboxLock = NSLock()
    private var inbox = VideoDecodeInbox()

    private var _onDecodedFrame: ((CVPixelBuffer, Double, Bool, Bool, UInt64) -> Void)?
    var onDecodedFrame: ((CVPixelBuffer, Double, Bool, Bool, UInt64) -> Void)? {
        get {
            os_unfair_lock_lock(stateLock)
            defer { os_unfair_lock_unlock(stateLock) }
            return _onDecodedFrame
        }
        set {
            os_unfair_lock_lock(stateLock)
            _onDecodedFrame = newValue
            os_unfair_lock_unlock(stateLock)
        }
    }
    var onSampleBuffer: ((CMSampleBuffer, Bool) -> Void)?
    var onDecodeError: ((UInt64) -> Void)?
    // Called only for VideoToolbox failures, never for parameter or IDR waits.
    var onHevcFailure: ((UInt64) -> Void)?
    var onYuv444Fallback: (() -> Void)?

    private let decodeQueue = DispatchQueue(label: "com.lumadesk.vtdecode", qos: .userInteractive)
    private let stateLock: UnsafeMutablePointer<os_unfair_lock>
    private var foregroundObserver: NSObjectProtocol?
    private var backgroundObserver: NSObjectProtocol?
    private var inlineDecodingSuspended = false
    private var needsKeyframe = true
    private var consecutiveDecodeErrors = 0
    private var consecutiveSilentDrops = 0
    private var lastKeyframeRequestAt: CFTimeInterval = 0
    private var keyframeRetryStep = 0
    private var lastDecodedOutputAt: CFTimeInterval = 0
    private var stallStartAt: CFTimeInterval = 0
    private var decoderGeneration: UInt64 = 0

    private static let keyframeRetryIntervals: [CFTimeInterval] = [0.65, 1.1, 1.8]

    init() {
        self.stateLock = UnsafeMutablePointer<os_unfair_lock>.allocate(capacity: 1)
        self.stateLock.initialize(to: os_unfair_lock())
        foregroundObserver = NotificationCenter.default.addObserver(
            forName: UIApplication.willEnterForegroundNotification, object: nil, queue: .main
        ) { [weak self] _ in
            self?.setInlineDecodingSuspended(false)
        }
        backgroundObserver = NotificationCenter.default.addObserver(
            forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main
        ) { [weak self] _ in
            self?.setInlineDecodingSuspended(true)
        }
    }

    deinit {
        if let observer = foregroundObserver { NotificationCenter.default.removeObserver(observer) }
        if let observer = backgroundObserver { NotificationCenter.default.removeObserver(observer) }
        if let decoder = session { VTDecompressionSessionInvalidate(decoder) }
        stateLock.deinitialize(count: 1)
        stateLock.deallocate()
    }

    private func resetInlineDecoder() {
        os_unfair_lock_lock(stateLock)
        decoderGeneration &+= 1
        consecutiveDecodeErrors = 0
        consecutiveSilentDrops = 0
        lastKeyframeRequestAt = 0
        keyframeRetryStep = 0
        stallStartAt = 0
        os_unfair_lock_unlock(stateLock)
        if let decoder = session { VTDecompressionSessionInvalidate(decoder) }
        session = nil
        needsKeyframe = true
    }

    private func setInlineDecodingSuspended(_ suspended: Bool) {
        decodeQueue.async { [weak self] in
            guard let self = self else { return }
            os_unfair_lock_lock(self.stateLock)
            let changed = self.inlineDecodingSuspended != suspended
            if changed {
                self.inlineDecodingSuspended = suspended
            }
            os_unfair_lock_unlock(self.stateLock)
            guard changed else { return }
            self.resetInlineDecoder()
            if !suspended { self.requestKeyframeForRecovery() }
        }
    }

    private func recoverInlineDecoder(generation: UInt64) {
        os_unfair_lock_lock(stateLock)
        let active = (decoderGeneration == generation && !inlineDecodingSuspended)
        os_unfair_lock_unlock(stateLock)
        guard active else { return }
        resetInlineDecoder()
        requestKeyframeForRecovery()
    }

    func resetInlineForRecovery(completion: @escaping () -> Void) {
        inboxLock.lock()
        defer { inboxLock.unlock() }
        inbox.restart()
        decodeQueue.async { [weak self] in
            guard let self else { return }
            self.resetInlineDecoder()
            self.needsSampleSync = true
            completion()
        }
    }

    private func requestKeyframeForRecovery() {
        os_unfair_lock_lock(stateLock)
        lastKeyframeRequestAt = CACurrentMediaTime()
        os_unfair_lock_unlock(stateLock)
        if let owner = inputFormat?.connection { onDecodeError?(owner) }
    }

    private func maybeRetryKeyframeRequest(connection: UInt64? = nil) {
        let now = CACurrentMediaTime()
        os_unfair_lock_lock(stateLock)
        guard !inlineDecodingSuspended else {
            os_unfair_lock_unlock(stateLock)
            return
        }
        let interval = Self.keyframeRetryIntervals[min(keyframeRetryStep, Self.keyframeRetryIntervals.count - 1)]
        let shouldRequest = (lastKeyframeRequestAt == 0 || (now - lastKeyframeRequestAt) >= interval)
        if shouldRequest {
            lastKeyframeRequestAt = now
            if keyframeRetryStep + 1 < Self.keyframeRetryIntervals.count {
                keyframeRetryStep += 1
            }
        }
        os_unfair_lock_unlock(stateLock)
        if shouldRequest, let owner = connection ?? inputFormat?.connection {
            onDecodeError?(owner)
        }
    }

    private func noteCodecFailure() {
        guard let input = inputFormat, input.codec == .hevc, !input.yuv444, !input.hdr10 else { return }
        onHevcFailure?(input.connection)
    }

    private func handleDecodeFailure() {
        noteCodecFailure()
        needsKeyframe = true
        os_unfair_lock_lock(stateLock)
        consecutiveDecodeErrors += 1
        let shouldReset = consecutiveDecodeErrors >= 2
        os_unfair_lock_unlock(stateLock)
        if shouldReset { resetInlineDecoder() }
        requestKeyframeForRecovery()
    }

    func beginStream(connection: UInt64) {
        inboxLock.lock()
        inbox.reset(connection: connection)
        inboxLock.unlock()
    }

    func invalidate() {
        inboxLock.lock()
        inbox.reset(connection: nil)
        decodeQueue.async { [weak self] in
            self?.resetInlineDecoder()
            self?.formatDesc = nil
            self?.inputFormat = nil
            self?.parameters = nil
            self?.needsSampleSync = true
        }
        inboxLock.unlock()
    }

    func decodeAnnexB(
        _ data: Data,
        codec: VideoCodecId,
        width: UInt32,
        height: UInt32,
        isFullRange: Bool = true,
        isHdr10: Bool = false,
        isYuv444: Bool = false,
        syncHint: Bool,
        connectionGeneration: UInt64
    ) {
        let format = DecoderInputFormat(
            codec: codec, width: width, height: height, fullRange: isFullRange,
            hdr10: isHdr10, yuv444: isYuv444, connection: connectionGeneration
        )
        let frame = VideoDecodeInbox.Frame(format: format, arrival: CACurrentMediaTime(),
                                           data: data, syncHint: syncHint)
        inboxLock.lock()
        let ticket = inbox.offer(frame)
        inboxLock.unlock()
        if let ticket { scheduleNext(ticket) }
    }

    private func scheduleNext(_ ticket: UInt64) {
        decodeQueue.async { [weak self] in
            guard let self else { return }
            self.inboxLock.lock()
            let work = self.inbox.next(ticket, now: CACurrentMediaTime())
            self.inboxLock.unlock()
            guard let work else { return }
            switch work {
            case .decode(let frame):
                self.decodeSync(frame)
            case .requestSync(let owner):
                // Pressure is a missing reference, not a VideoToolbox fault.
                self.needsSampleSync = true
                self.needsKeyframe = true
                self.maybeRetryKeyframeRequest(connection: owner)
            }
            // Let foreground/reset work run between pictures, even during a burst.
            self.scheduleNext(ticket)
        }
    }

    private func decodeSync(_ frame: VideoDecodeInbox.Frame) {
        let t0 = CACurrentMediaTime()
        let nextFormat = frame.format
        let codec = nextFormat.codec
        let isFullRange = nextFormat.fullRange
        let isHdr10 = nextFormat.hdr10
        let connectionGeneration = nextFormat.connection
        if inputFormat != nextFormat {
            resetInlineDecoder()
            formatDesc = nil
            parameters = nil
            needsSampleSync = true
            inputFormat = nextFormat
            activeFullRange = isFullRange
            activeHdr10 = isHdr10
            activeYuv444 = nextFormat.yuv444
        }

        guard let unit = frame.parsed ?? VideoAccessUnit.parse(frame.data, codec: codec) else {
            // Never splice a partial SPS/PPS/VPS into a valid description.
            if parameters != nil || session != nil { resetInlineDecoder() }
            formatDesc = nil
            parameters = nil
            needsSampleSync = true
            maybeRetryKeyframeRequest()
            return
        }
        if let next = unit.headers, parameters != next {
            if parameters != nil || session != nil { resetInlineDecoder() }
            parameters = next
            formatDesc = nil
            needsSampleSync = true
        }
        if formatDesc == nil { updateFormatDescription(codec: codec) }
        guard !unit.avcc.isEmpty else { return }
        let isIdrFrame = unit.randomAccess
        guard let formatDesc, !needsSampleSync || isIdrFrame else {
            maybeRetryKeyframeRequest()
            return
        }
        let avcc = unit.avcc

        let count = avcc.count
        var blockBuffer: CMBlockBuffer?
        let status1 = avcc.withUnsafeBytes { rawPtr -> OSStatus in
            guard let base = rawPtr.baseAddress else { return -1 }
            var bb: CMBlockBuffer?
            let st = CMBlockBufferCreateWithMemoryBlock(
                allocator: kCFAllocatorDefault,
                memoryBlock: nil,
                blockLength: count,
                blockAllocator: kCFAllocatorDefault,
                customBlockSource: nil,
                offsetToData: 0,
                dataLength: count,
                flags: 0,
                blockBufferOut: &bb
            )
            guard st == kCMBlockBufferNoErr, let created = bb else { return st }
            let st2 = CMBlockBufferReplaceDataBytes(
                with: base,
                blockBuffer: created,
                offsetIntoDestination: 0,
                dataLength: count
            )
            blockBuffer = created
            return st2
        }
        guard status1 == kCMBlockBufferNoErr, let bb = blockBuffer else { return }

        var sampleBuffer: CMSampleBuffer?
        var sampleSize = count
        var timing = CMSampleTimingInfo(
            duration: CMTime(value: 1, timescale: 120),
            presentationTimeStamp: CMClockGetTime(CMClockGetHostTimeClock()),
            decodeTimeStamp: .invalid
        )
        let st3 = CMSampleBufferCreateReady(
            allocator: kCFAllocatorDefault,
            dataBuffer: bb,
            formatDescription: formatDesc,
            sampleCount: 1,
            sampleTimingEntryCount: 1,
            sampleTimingArray: &timing,
            sampleSizeEntryCount: 1,
            sampleSizeArray: &sampleSize,
            sampleBufferOut: &sampleBuffer
        )
        guard st3 == noErr, let sb = sampleBuffer else { return }

        if isIdrFrame { needsSampleSync = false }
        if let tap = onSampleBuffer {
            if let attachments = CMSampleBufferGetSampleAttachmentsArray(sb, createIfNecessary: true) {
                let dict = unsafeBitCast(CFArrayGetValueAtIndex(attachments, 0), to: CFMutableDictionary.self)
                CFDictionarySetValue(
                    dict,
                    Unmanaged.passUnretained(kCMSampleAttachmentKey_DisplayImmediately).toOpaque(),
                    Unmanaged.passUnretained(kCFBooleanTrue).toOpaque()
                )
                if !isIdrFrame {
                    CFDictionarySetValue(
                        dict,
                        Unmanaged.passUnretained(kCMSampleAttachmentKey_NotSync).toOpaque(),
                        Unmanaged.passUnretained(kCFBooleanTrue).toOpaque()
                    )
                }
            }
            tap(sb, isIdrFrame)
        }

        os_unfair_lock_lock(stateLock)
        let suspended = inlineDecodingSuspended
        if isIdrFrame {
            keyframeRetryStep = 0
            lastKeyframeRequestAt = 0
        }
        let generation = decoderGeneration
        os_unfair_lock_unlock(stateLock)
        guard !suspended else { return }
        if needsKeyframe && !isIdrFrame {
            maybeRetryKeyframeRequest()
            return
        }
        if session == nil { createInlineDecoder(formatDesc: formatDesc) }
        guard let session = session else {
            if isIdrFrame {
                noteCodecFailure()
                requestKeyframeForRecovery()
            }
            return
        }
        needsKeyframe = false
        var flagsOut = VTDecodeInfoFlags()
        let fullRangeCopy = isFullRange
        let hdr10Copy = isHdr10
        let decodeStatus = VTDecompressionSessionDecodeFrame(
            session,
            sampleBuffer: sb,
            flags: [._EnableAsynchronousDecompression],
            infoFlagsOut: &flagsOut
        ) { [weak self] status, _, imageBuffer, _, _ in
            guard let self = self else { return }
            if status == noErr, let pb = imageBuffer {
                let layout = DecodedPlaneLayout(pixelFormat: CVPixelBufferGetPixelFormatType(pb))
                if let layout, !layout.accepts(pb) {
                    self.decodeQueue.async { [weak self] in
                        self?.recoverInlineDecoder(generation: generation)
                    }
                    return
                }
                let now = CACurrentMediaTime()
                os_unfair_lock_lock(self.stateLock)
                let valid = (self.decoderGeneration == generation && !self.inlineDecodingSuspended)
                let frameCallback = valid ? self._onDecodedFrame : nil
                if valid {
                    self.consecutiveDecodeErrors = 0
                    self.consecutiveSilentDrops = 0
                    self.keyframeRetryStep = 0
                    self.lastKeyframeRequestAt = 0
                    self.stallStartAt = 0
                    self.lastDecodedOutputAt = now
                }
                os_unfair_lock_unlock(self.stateLock)
                if let frameCallback {
                    let ms = (now - t0) * 1000.0
                    frameCallback(pb, ms, layout?.fullRange ?? fullRangeCopy,
                                  hdr10Copy && layout?.tenBit == true, connectionGeneration)
                }
                return
            }

            self.decodeQueue.async { [weak self] in
                guard let self = self else { return }
                os_unfair_lock_lock(self.stateLock)
                let valid = (self.decoderGeneration == generation && !self.inlineDecodingSuspended)
                os_unfair_lock_unlock(self.stateLock)
                guard valid else { return }
                if status == kVTInvalidSessionErr {
                    self.recoverInlineDecoder(generation: generation)
                } else if status != noErr {
                    if self.activeYuv444 {
                        self.activeYuv444 = false
                        self.resetInlineDecoder()
                        self.needsKeyframe = true
                        DispatchQueue.main.async { self.onYuv444Fallback?() }
                    } else {
                        self.handleDecodeFailure()
                    }
                } else {
                    let now = CACurrentMediaTime()
                    os_unfair_lock_lock(self.stateLock)
                    self.consecutiveSilentDrops += 1
                    if self.stallStartAt == 0 {
                        self.stallStartAt = now
                    }
                    let drops = self.consecutiveSilentDrops
                    let lastOut = self.lastDecodedOutputAt
                    let stallStart = self.stallStartAt
                    os_unfair_lock_unlock(self.stateLock)
                    let stalledSinceLastOutput = drops >= 2
                        && lastOut > 0
                        && (now - lastOut) >= 0.9
                    if drops >= 3
                        || stalledSinceLastOutput
                        || (now - stallStart) >= 0.9 {
                        self.handleDecodeFailure()
                    }
                }
            }
        }
        if decodeStatus == kVTInvalidSessionErr {
            recoverInlineDecoder(generation: generation)
        } else if decodeStatus != noErr {
            handleDecodeFailure()
        }
    }

    private func updateFormatDescription(codec: VideoCodecId) {
        var newDesc: CMVideoFormatDescription?
        let status: OSStatus

        switch codec {
        case .h264:
            guard let sps = parameters?.sps, let pps = parameters?.pps else { return }
            status = sps.withUnsafeBytes { spsPtr in
                pps.withUnsafeBytes { ppsPtr in
                    let ptrs: [UnsafePointer<UInt8>] = [
                        spsPtr.bindMemory(to: UInt8.self).baseAddress!,
                        ppsPtr.bindMemory(to: UInt8.self).baseAddress!
                    ]
                    let sizes: [Int] = [sps.count, pps.count]
                    return CMVideoFormatDescriptionCreateFromH264ParameterSets(
                        allocator: kCFAllocatorDefault,
                        parameterSetCount: 2,
                        parameterSetPointers: ptrs,
                        parameterSetSizes: sizes,
                        nalUnitHeaderLength: 4,
                        formatDescriptionOut: &newDesc
                    )
                }
            }
        case .hevc:
            guard let vps = parameters?.vps, let sps = parameters?.sps, let pps = parameters?.pps else { return }
            status = vps.withUnsafeBytes { vpsPtr in
                sps.withUnsafeBytes { spsPtr in
                    pps.withUnsafeBytes { ppsPtr in
                        let ptrs: [UnsafePointer<UInt8>] = [
                            vpsPtr.bindMemory(to: UInt8.self).baseAddress!,
                            spsPtr.bindMemory(to: UInt8.self).baseAddress!,
                            ppsPtr.bindMemory(to: UInt8.self).baseAddress!
                        ]
                        let sizes: [Int] = [vps.count, sps.count, pps.count]
                        return CMVideoFormatDescriptionCreateFromHEVCParameterSets(
                            allocator: kCFAllocatorDefault,
                            parameterSetCount: 3,
                            parameterSetPointers: ptrs,
                            parameterSetSizes: sizes,
                            nalUnitHeaderLength: 4,
                            extensions: nil,
                            formatDescriptionOut: &newDesc
                        )
                    }
                }
            }
        }

        guard status == noErr, let desc = newDesc else { return }

        formatDesc = desc
    }

    private func createInlineDecoder(formatDesc: CMVideoFormatDescription) {
        let pixFmt: OSType
        if activeYuv444 {
            pixFmt = activeFullRange
                ? kCVPixelFormatType_444YpCbCr8BiPlanarFullRange
                : kCVPixelFormatType_444YpCbCr8BiPlanarVideoRange
        } else if activeHdr10 {
            pixFmt = activeFullRange
                ? kCVPixelFormatType_420YpCbCr10BiPlanarFullRange
                : kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange
        } else {
            pixFmt = activeFullRange
                ? kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
                : kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        }

        let dstAttrs: [String: Any] = [
            kCVPixelBufferPixelFormatTypeKey as String: pixFmt,
            kCVPixelBufferMetalCompatibilityKey as String: true
        ]
        var newSession: VTDecompressionSession?
        var createStatus = VTDecompressionSessionCreate(
            allocator: kCFAllocatorDefault,
            formatDescription: formatDesc,
            decoderSpecification: nil,
            imageBufferAttributes: dstAttrs as CFDictionary,
            outputCallback: nil,
            decompressionSessionOut: &newSession
        )
        // Some decoders accept the bitstream but reject the requested output
        // layout. Inspect the actual pixel format before sampling Metal planes.
        if createStatus != noErr || newSession == nil {
            let fallbackAttrs: [String: Any] = [
                kCVPixelBufferMetalCompatibilityKey as String: true
            ]
            createStatus = VTDecompressionSessionCreate(
                allocator: kCFAllocatorDefault,
                formatDescription: formatDesc,
                decoderSpecification: nil,
                imageBufferAttributes: fallbackAttrs as CFDictionary,
                outputCallback: nil,
                decompressionSessionOut: &newSession
            )
            // If native 4:4:4 decompression is still unsupported on this device, safely fall back to 4:2:0
            if activeYuv444 && (createStatus != noErr || newSession == nil) {
                let yuv420Fmt: OSType = activeFullRange
                    ? kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
                    : kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
                let yuv420Attrs: [String: Any] = [
                    kCVPixelBufferPixelFormatTypeKey as String: yuv420Fmt,
                    kCVPixelBufferMetalCompatibilityKey as String: true
                ]
                createStatus = VTDecompressionSessionCreate(
                    allocator: kCFAllocatorDefault,
                    formatDescription: formatDesc,
                    decoderSpecification: nil,
                    imageBufferAttributes: yuv420Attrs as CFDictionary,
                    outputCallback: nil,
                    decompressionSessionOut: &newSession
                )
                if createStatus == noErr {
                    activeYuv444 = false
                    needsKeyframe = true
                    DispatchQueue.main.async { [weak self] in
                        self?.onYuv444Fallback?()
                    }
                }
            }
        }
        if createStatus == noErr, let created = newSession {
            VTSessionSetProperty(created, key: kVTDecompressionPropertyKey_RealTime, value: kCFBooleanTrue)
            session = created
        }
    }
}
