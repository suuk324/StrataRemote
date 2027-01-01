/// Decoder parameter sets describe one exact stream configuration. A surface
/// recreation alone is allowed to reuse them, a different format is not.
struct DecoderInputFormat: Equatable {
    let codec: VideoCodecId
    let width: UInt32
    let height: UInt32
    let fullRange: Bool
    let hdr10: Bool
    let yuv444: Bool
    let connection: UInt64
}

/// Direct Metal sampling is restricted to the known two-plane layouts.
/// Row sizes are bytes, while the interleaved chroma plane is measured in pairs.
struct DecodedPlaneLayout {
    let fullRange: Bool
    let tenBit: Bool
    let is444: Bool

    func accepts(width: Int, height: Int, planes: Int,
                 plane: (Int) -> (width: Int, height: Int, stride: Int)) -> Bool {
        guard width > 0, height > 0, planes == 2 else { return false }
        let y = plane(0)
        let uv = plane(1)
        let uvWidth = is444 ? width : width / 2 + width % 2
        let uvHeight = is444 ? height : height / 2 + height % 2
        let component = tenBit ? 2 : 1
        return y.width == width && y.height == height && y.stride / component >= width
            && uv.width == uvWidth && uv.height == uvHeight
            && uv.stride / (2 * component) >= uvWidth
    }
}
