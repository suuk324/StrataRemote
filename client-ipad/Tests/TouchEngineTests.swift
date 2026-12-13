import CoreGraphics
import XCTest
@testable import LumaDeskProtocol

final class TouchEngineTests: XCTestCase {
    func testVirtualMouseTipReachesEveryPhysicalCorner() {
        let canvas = CGSize(width: 844, height: 390)
        let geometry = VirtualMouseGeometry(canvas: canvas, tipOffset: CGPoint(x: -7, y: -67))
        let corners = [CGPoint.zero, CGPoint(x: canvas.width, y: 0),
                       CGPoint(x: 0, y: canvas.height), CGPoint(x: canvas.width, y: canvas.height)]
        for corner in corners {
            let center = geometry.center(forTip: corner)
            XCTAssertEqual(geometry.tip(for: center), corner)
            XCTAssertEqual(geometry.clampedCenter(center), center)
        }
        XCTAssertEqual(geometry.clampedCenter(CGPoint(x: 2000, y: 2000)),
                       CGPoint(x: canvas.width + 7, y: canvas.height + 67))
    }

    func testPinchAnchorCompensatesForKeyboardShift() {
        let anchor = PinchZoomAnchor(startZoom: 2, startPan: .zero,
                                     startCentroidNorm: CGPoint(x: 0.5, y: 0.5), startKeyboardShift: 0.25)
        let result = anchor.evaluate(cumulativeScale: 1, currentCentroidNorm: CGPoint(x: 0.5, y: 0.5),
                                     baseScale: SIMD2<Float>(1, 1), keyboardShift: 0.5)
        XCTAssertEqual(result.pan.y, -0.25, accuracy: 0.001)
    }

    func test120HzCumulativePinchZoomDoesNotDeadlockAt1x() {
        let anchor = PinchZoomAnchor(
            startZoom: 1.0,
            startPan: .zero,
            startCentroidNorm: CGPoint(x: 0.5, y: 0.5)
        )
        let baseScale = SIMD2<Float>(1.0, 1.0)

        // Simulate 120Hz incremental tiny steps building up cumulative scale from 1.0 -> 2.4
        var latestZoom: Float = 1.0
        for step in 1...140 {
            let cumulative = 1.0 + CGFloat(step) * 0.01
            let res = anchor.evaluate(
                cumulativeScale: cumulative,
                currentCentroidNorm: CGPoint(x: 0.5, y: 0.5),
                baseScale: baseScale
            )
            latestZoom = res.zoom
        }
        XCTAssertGreaterThan(latestZoom, 2.35)
        XCTAssertLessThanOrEqual(latestZoom, 5.0)
    }

    func testSubpixelScrollAccumulatorPreservesSlow120HzDrags() {
        var accum = SubpixelScrollAccumulator()
        var totalY: Int = 0
        // 30 frames of tiny 0.5pt motion at 120Hz should accumulate cleanly instead of truncating to 0
        for _ in 0..<30 {
            let (_, wy) = accum.step(dx: 0, dy: 0.5, naturalScrolling: true, gain: 3.2)
            totalY += Int(wy)
        }
        XCTAssertGreaterThanOrEqual(totalY, 36)
    }

    func testTwoFingerArbiterSeparatesPinchFromParallelScroll() {
        let arbiter = TwoFingerGestureArbiter(
            pointA: CGPoint(x: 100, y: 200),
            pointB: CGPoint(x: 200, y: 200)
        )
        // Parallel downward drag -> scroll
        XCTAssertEqual(
            arbiter.classify(currentA: CGPoint(x: 100, y: 218), currentB: CGPoint(x: 200, y: 218)),
            .scroll
        )
        // Outward spread -> pinchZoomPan
        XCTAssertEqual(
            arbiter.classify(currentA: CGPoint(x: 82, y: 200), currentB: CGPoint(x: 218, y: 200)),
            .pinchZoomPan
        )
    }

    func testDoubleTapJitterLockStabilizesDesktopCoords() {
        var mapper = DesktopCoordinateMapper()
        let viewSize = CGSize(width: 1000, height: 500)
        let rect = CGRect(x: 0, y: 0, width: 1, height: 1)

        let first = mapper.mapTapWithDoubleTapLock(CGPoint(x: 500, y: 250), now: 10.0, in: viewSize, renderedRectNormalized: rect)
        let second = mapper.mapTapWithDoubleTapLock(CGPoint(x: 508, y: 255), now: 10.12, in: viewSize, renderedRectNormalized: rect)
        XCTAssertEqual(first.0, second.0)
        XCTAssertEqual(first.1, second.1)

        // Farther tap after timeout unlocks normally
        let third = mapper.mapTapWithDoubleTapLock(CGPoint(x: 800, y: 250), now: 10.50, in: viewSize, renderedRectNormalized: rect)
        XCTAssertNotEqual(first.0, third.0)
    }

    func testApplePencilPressureAndTiltClamping() {
        XCTAssertEqual(ApplePencilMath.mapPressure(force: 0, maxForce: 4.16), 0)
        XCTAssertEqual(ApplePencilMath.mapPressure(force: 2.08, maxForce: 4.16), 512)
        XCTAssertEqual(ApplePencilMath.mapPressure(force: 9.0, maxForce: 4.16), 1024)

        let perpendicular = ApplePencilMath.mapTiltDegrees(altitudeRad: .pi / 2, azimuthUnitVector: CGVector(dx: 1, dy: 0))
        XCTAssertEqual(perpendicular.0, 0)
        XCTAssertEqual(perpendicular.1, 0)

        let tilted = ApplePencilMath.mapTiltDegrees(altitudeRad: .pi / 4, azimuthUnitVector: CGVector(dx: 1, dy: 0))
        XCTAssertEqual(tilted.0, 45)
        XCTAssertEqual(tilted.1, 0)
    }

    func testBlackBarStrictMappingAndTwoFingerGuard() {
        let viewSize = CGSize(width: 1000, height: 500)
        let letterboxedRect = CGRect(x: 0.125, y: 0.0, width: 0.75, height: 1.0)

        // Left & right black bars MUST return nil (never emit fallback clicks!)
        XCTAssertNil(DesktopCoordinateMapper.mapStrictViewPoint(CGPoint(x: 50, y: 250), in: viewSize, renderedRectNormalized: letterboxedRect))
        XCTAssertNil(DesktopCoordinateMapper.resolveDirectTouchTwoFingerTap(centroid: CGPoint(x: 50, y: 250), in: viewSize, renderedRectNormalized: letterboxedRect))
        XCTAssertNil(DesktopCoordinateMapper.resolveDirectTouchTwoFingerTap(centroid: CGPoint(x: 950, y: 250), in: viewSize, renderedRectNormalized: letterboxedRect))

        // Inside desktop viewport maps accurately
        let center = DesktopCoordinateMapper.resolveDirectTouchTwoFingerTap(
            centroid: CGPoint(x: 500, y: 250),
            in: viewSize,
            renderedRectNormalized: letterboxedRect
        )
        XCTAssertEqual(center?.0, 32768)
        XCTAssertEqual(center?.1, 32768)
    }

    func testKeyboardAvoidanceDualAnchorAndObstructionMath() {
        // Touch mode always prefers lastTouchAnchorNormY even if cursor moved recently
        XCTAssertEqual(
            KeyboardAvoidanceMath.selectAnchorNormY(
                isTouchMode: true,
                lastTouchAnchorNormY: 0.85,
                cursorNormY: 0.25,
                cursorMovedRecently: true
            ),
            0.85,
            accuracy: 0.001
        )
        // Trackpad mode follows cursor when mouse moved recently
        XCTAssertEqual(
            KeyboardAvoidanceMath.selectAnchorNormY(
                isTouchMode: false,
                lastTouchAnchorNormY: 0.85,
                cursorNormY: 0.30,
                cursorMovedRecently: true
            ),
            0.30,
            accuracy: 0.001
        )

        let viewHeight: CGFloat = 400
        let obstruction = KeyboardAvoidanceMath.computeTotalObstructionHeight(
            systemKeyboardHeight: 162,
            shortcutOrPreviewHeight: 48,
            accessoryPadding: 48
        )
        XCTAssertEqual(obstruction, 258)

        let unshiftedRect = CGRect(x: 0, y: 0, width: 1, height: 1)
        let shift = KeyboardAvoidanceMath.computeShiftNdcY(
            viewHeight: viewHeight,
            renderedRectNormalized: unshiftedRect,
            renderedKeyboardShiftNdcY: 0,
            anchorNormY: 0.80,
            obstructionHeight: obstruction,
            manualOffsetPt: 0
        )
        XCTAssertGreaterThan(shift, 0.8)

        // Verify coordinate accuracy after shifting viewport upward by `shift`
        let shiftedRect = CGRect(x: 0, y: -CGFloat(shift) * 0.5, width: 1, height: 1)
        let visibleBottom = viewHeight - obstruction
        let shiftedAnchorY = (shiftedRect.minY + shiftedRect.height * 0.80) * viewHeight
        XCTAssertLessThan(shiftedAnchorY, visibleBottom)

        let mapped = DesktopCoordinateMapper.mapStrictViewPoint(
            CGPoint(x: 400, y: shiftedAnchorY),
            in: CGSize(width: 800, height: viewHeight),
            renderedRectNormalized: shiftedRect
        )
        XCTAssertNotNil(mapped)
        XCTAssertEqual(Double(mapped?.1 ?? 0) / 65535.0, 0.80, accuracy: 0.002)

        // Manual upward nudge increases shift cleanly while clamped inside desktop bounds
        let nudgedUp = KeyboardAvoidanceMath.computeShiftNdcY(
            viewHeight: viewHeight,
            renderedRectNormalized: unshiftedRect,
            renderedKeyboardShiftNdcY: 0,
            anchorNormY: 0.20,
            obstructionHeight: obstruction,
            manualOffsetPt: 56
        )
        XCTAssertGreaterThan(nudgedUp, 0.25)
    }
}
