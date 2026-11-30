// The four-finger gesture recognizer behind Trackpad.swift: raw trackpad
// frames in, playback, volume steps and track skips out. Pure and deterministic (no
// AppKit, no clock), so the self-test and `trackpad-replay` drive it with
// synthetic or recorded frames exactly as the app does with live ones.
//
// The pipeline, per trackpad:
//
// 1. Contacts. Only contacts in the touching states count; a contact whose
//    ellipse is palm-sized (a thumb or palm) is not a finger. The gesture
//    needs four fingers and nothing else touching until it is decided: a
//    fifth contact, even a thumb's, makes it a grab or a resting hand.
// 2. Motion. The hand's translation is the median of the per-finger deltas
//    over the fingers present in both frames, summed: a finger landing or
//    lifting moves the centroid but not the median, so the volume doesn't
//    jump when the contact set changes.
// 3. Intent. Four fingers down make the gesture *possible* (and the scroll
//    events stop, Trackpad.swift). Once the hand has moved `lockMM`, a small
//    logistic-regression model scores how deliberate the motion is from its
//    shape: coherence (do all fingers move the same way, not a pinch or a
//    rotation), participation (do all four move, not three and a resting
//    thumb), straightness and how close together the fingers landed. The
//    weights are hand-set (`IntentModel.standard`) until `trackpad-train`
//    fits them to recordings of the owner's own hands.
// 4. Axis. The direction locks once, to vertical or horizontal, inside a
//    cone (`axisRatio`); a diagonal waits for more travel. It stays locked
//    until the fingers lift.
// 5. Output. Vertical: a detent quantizer, one volume step per `stepMM` of
//    travel from the anchor, which moves by one step at each detent, so
//    turning back takes a full step and jitter never flips a step back and
//    forth. The travel is accelerated like the pointer: below
//    `accelFromSpeed` a millimetre counts once (fine control), rising
//    smoothly to `accelMax` times at `accelToSpeed`, so a quick flick
//    sweeps the whole range. The speed is a One Euro filter's (Casiez et
//    al. 2012).
//    Horizontal: a commit point at `trackMM`, like Safari's swipe back.
//    The haptics are Android's expressive notification swipe
//    (MagneticNotificationRowManagerImpl, Android 16): short of the commit
//    point a low tick every 60 ms, also while the fingers rest, swelling
//    from nothing with the progress (`skipProgress`); crossing it one click
//    (commit), and past it nothing more. Going back under it by 22 % with
//    the fingers still down clicks again (uncommit) and the ticks resume.
//    The direction is the one the swipe started in: going back fades the
//    ticks out, and past the start there are none and no skip the other
//    way. The skip happens when the fingers lift,
//    committed, or after a flick: `flickMM` at `flickSpeed` within the last
//    150 ms.
//
// Undecided, the gesture fails when fewer than three fingers remain for
// `endGrace` seconds (a finger lifting briefly doesn't end it). Once it has
// started it goes on until the last finger lifts: two or one remaining
// finger still steps the volume. The scroll stays captured until every
// finger is off.

import Foundation

/// One contact of a frame, in millimetres from the trackpad's bottom-left
/// corner (y up).
struct TouchContact: Codable, Equatable {
    /// The contact's path: the same finger keeps it while it touches.
    var id: Int32
    /// MultitouchSupport's: 1 start in range, 2 hover, 3 make touch,
    /// 4 touching, 5 break touch, 6 linger, 7 out of range.
    var state: Int32
    var x: Double
    var y: Double
    /// zTotal: the contact's capacitance, about its area times pressure.
    var size: Double
    /// The contact ellipse's axes (mm).
    var major: Double
    var minor: Double

    var touching: Bool { state == 3 || state == 4 }
}

struct TouchFrame: Codable {
    /// Seconds (the sensor's clock).
    var t: Double
    var contacts: [TouchContact]
}

enum GestureAction: String, Codable, Equatable {
    case playPause, volumeUp, volumeDown, nextTrack, previousTrack
    /// Haptics only: a crumble tick towards the commit point (its strength
    /// is `skipProgress`), crossing it, and crossing back.
    case skipTick, skipCommit, skipUncommit

    var isFeedback: Bool { self == .skipTick || self == .skipCommit || self == .skipUncommit }
}

/// Distances in mm, times in seconds. `~/Library/Application Support/Prism/
/// trackpad.json` overrides any of them by name (Trackpad.swift).
struct GestureTuning: Codable, Equatable {
    /// Travel per volume step.
    var stepMM = 3.0
    /// The volume each step changes (0…1). 1/16 is the volume keys' step and
    /// uses them (the system's HUD); finer steps set the volume directly.
    var volumeStep = 1.0 / 32
    /// The vertical travel's gain: 1 up to `accelFromSpeed` (mm/s), rising
    /// smoothly to `accelMax` at `accelToSpeed`. The owner's slow swipes run
    /// 40–50 mm/s, quick ones peak at 160–300.
    var accelMax = 8.0
    var accelFromSpeed = 60.0
    var accelToSpeed = 260.0
    /// Travel before the intent and the axis are decided.
    var lockMM = 4.0
    /// A diagonal motion waits for this much travel before it picks its
    /// dominant axis; a motion still not deliberate here fails.
    var decideByMM = 12.0
    /// The axis locks when one component is this many times the other
    /// (1.6: within 32° of the axis).
    var axisRatio = 1.6
    /// Horizontal travel that skips a track.
    var trackMM = 16.0
    /// Horizontal travel that skips a track at flick speed (mm/s).
    var flickMM = 7.0
    var flickSpeed = 220.0
    /// How long fewer than three fingers may touch before an undecided
    /// gesture fails.
    var endGrace = 0.06
    /// A contact whose ellipse's major axis is longer than this is a palm or
    /// a resting thumb, not a finger. Recorded on the owner's MacBook Pro:
    /// fingertips 8 mm (at most 11.5 mid-swipe), thumbs and palms 15–21.
    var palmMajorMM = 13.5
    /// Swipe right skips to the next track (as ⏭ points); true swaps it.
    var leftIsNext = false
    /// Back from the commit point by this much uncommits (Android's attach
    /// threshold is 56 of the detach's 72 dp: 22 %).
    var uncommitMM = 3.5
    /// The pull ticks' interval (s), Android's VIBRATION_TIME_THRESHOLD.
    var crumbleInterval = 0.06
    /// Swipe up raises the volume; false swaps it.
    var upIsLouder = true
    var enabled = true
    /// Logs every scroll event the tap sees and every change
    /// of the fingertip count (`log show --predicate 'category ==
    /// "trackpad"'`), to find what still scrolls or navigates.
    var logEvents = false

    init() {}

    /// Missing keys keep their defaults.
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        let d = GestureTuning()
        func v<T: Decodable>(_ key: CodingKeys, _ fallback: T) -> T { (try? c.decodeIfPresent(T.self, forKey: key)) ?? fallback }
        // A step or interval of 0 would loop forever on the frames' thread.
        func positive(_ key: CodingKeys, _ fallback: Double) -> Double { v(key, fallback) > 0 ? v(key, fallback) : fallback }
        stepMM = positive(.stepMM, d.stepMM)
        volumeStep = positive(.volumeStep, d.volumeStep)
        accelMax = v(.accelMax, d.accelMax)
        accelFromSpeed = v(.accelFromSpeed, d.accelFromSpeed)
        accelToSpeed = v(.accelToSpeed, d.accelToSpeed)
        lockMM = v(.lockMM, d.lockMM)
        decideByMM = v(.decideByMM, d.decideByMM)
        axisRatio = v(.axisRatio, d.axisRatio)
        trackMM = positive(.trackMM, d.trackMM)
        flickMM = v(.flickMM, d.flickMM)
        flickSpeed = v(.flickSpeed, d.flickSpeed)
        endGrace = v(.endGrace, d.endGrace)
        palmMajorMM = v(.palmMajorMM, d.palmMajorMM)
        leftIsNext = v(.leftIsNext, d.leftIsNext)
        uncommitMM = v(.uncommitMM, d.uncommitMM)
        crumbleInterval = positive(.crumbleInterval, d.crumbleInterval)
        upIsLouder = v(.upIsLouder, d.upIsLouder)
        enabled = v(.enabled, d.enabled)
        logEvents = v(.logEvents, d.logEvents)
    }
}

/// Logistic regression: P(deliberate swipe | features) =
/// σ(bias + Σ weights[i] · (features[i] − mean[i]) / scale[i]).
struct IntentModel: Codable, Equatable {
    static let featureNames = ["coherence", "participation", "scaleChange", "rotation", "straightness", "stagger"]

    var mean: [Double]
    var scale: [Double]
    var weights: [Double]
    var bias: Double
    var threshold: Double
    /// Where the weights come from: "hand-set" or what trained them.
    var source: String

    /// Hand-set: a coherent, straight four-finger motion scores about 0.99;
    /// a pinch, a rotation, or three fingers moving beside a resting thumb
    /// score under 0.25.
    static let standard = IntentModel(
        mean: [0, 0, 0, 0, 0, 0], scale: [1, 1, 1, 1, 1, 1],
        weights: [12, 24, -5, -5, 3, -4], bias: -32.5, threshold: 0.5, source: "hand-set")

    func logit(_ features: [Double]) -> Double {
        var z = bias
        for i in features.indices where i < weights.count {
            z += weights[i] * (features[i] - mean[i]) / (scale[i] == 0 ? 1 : scale[i])
        }
        return z
    }

    func probability(_ features: [Double]) -> Double { 1 / (1 + exp(-logit(features))) }

    var valid: Bool {
        let n = Self.featureNames.count
        return mean.count == n && scale.count == n && weights.count == n
            && (mean + scale + weights + [bias, threshold]).allSatisfy(\.isFinite)
    }
}

/// The One Euro filter (Casiez, Roussel, Vogel, CHI 2012): a low-pass whose
/// cutoff rises with speed, smooth when slow and without lag when fast.
struct OneEuroFilter {
    var minCutoff: Double
    var beta: Double
    var derivativeCutoff = 1.0
    private var value: Double?
    private var raw = 0.0
    private var derivative = 0.0
    private var time = 0.0

    init(minCutoff: Double, beta: Double, derivativeCutoff: Double = 1.0) {
        self.minCutoff = minCutoff
        self.beta = beta
        self.derivativeCutoff = derivativeCutoff
    }

    private static func alpha(cutoff: Double, dt: Double) -> Double {
        let tau = 1 / (2 * .pi * cutoff)
        return 1 / (1 + tau / dt)
    }

    mutating func filter(_ x: Double, at t: Double) -> Double {
        guard let previous = value, t > time else {
            value = x
            raw = x
            time = t
            return x
        }
        let dt = t - time
        // The paper differentiates against the filtered value, which lags a
        // steady motion and overstates its speed; `speed` is read here, so
        // this differentiates the raw values.
        let rawDerivative = (x - raw) / dt
        raw = x
        derivative += Self.alpha(cutoff: derivativeCutoff, dt: dt) * (rawDerivative - derivative)
        let cutoff = minCutoff + beta * abs(derivative)
        let filtered = previous + Self.alpha(cutoff: cutoff, dt: dt) * (x - previous)
        value = filtered
        time = t
        return filtered
    }

    /// The filtered derivative (units per second).
    var speed: Double { derivative }

    mutating func reset() {
        value = nil
        derivative = 0
    }
}

/// What the recognizer saw at its decision, for replay and training.
struct IntentDecision {
    var time: Double
    var features: [Double]
    var probability: Double
    var accepted: Bool
}

/// A tap requires four fingers to land within 80 ms and lift within 240 ms
/// of the first contact. Measure each finger's travel from where it touched
/// so that a short pinch or rotation cannot look like a stationary hand.
private struct FourFingerTap {
    private var startedAt: Double?
    private var reachedFour = false
    private var rejected = false
    private var anchors: [Int32: TouchContact] = [:]

    mutating func process(at t: Double, fingers: [Int32: TouchContact], touching: Int, eligible: Bool) -> Bool {
        if touching == 0 {
            let tapped = eligible && !rejected && reachedFour && t - (startedAt ?? t) <= 0.24
            self = Self()
            return tapped
        }
        guard !rejected else { return false }
        let start = startedAt ?? t
        startedAt = start
        guard eligible, touching == fingers.count, touching <= 4, t - start <= 0.24 else {
            rejected = true
            return false
        }

        if !reachedFour {
            guard t - start <= 0.08, anchors.keys.allSatisfy({ fingers[$0] != nil }) else {
                rejected = true
                return false
            }
            for (id, finger) in fingers where anchors[id] == nil { anchors[id] = finger }
            reachedFour = fingers.count == 4
        }
        for (id, finger) in fingers {
            guard let anchor = anchors[id], hypot(finger.x - anchor.x, finger.y - anchor.y) <= 3 else {
                rejected = true
                return false
            }
        }
        // A finger that lifts cannot rejoin the same tap.
        if reachedFour, fingers.count < anchors.count {
            anchors = anchors.filter { fingers[$0.key] != nil }
        }
        return false
    }
}

final class GestureRecognizer {
    enum Phase: Equatable {
        case idle
        /// Four fingers down, not yet decided.
        case possible
        case vertical
        case horizontal
        /// Decided against, or ended: waits for every finger to lift.
        case draining
    }

    private(set) var phase = Phase.idle
    var tuning: GestureTuning
    var model: IntentModel
    /// Called at every intent decision (replay, training).
    var onDecision: ((IntentDecision) -> Void)?

    /// Whether the trackpad's scroll events are being swallowed: from four
    /// fingers down until every finger is off.
    var capturing: Bool { phase != .idle }

    /// Fingertips touching in the last frame (thumbs and palms aside).
    private(set) var fingerCount = 0

    /// Whether the trackpad's scroll must stop: while capturing, and as soon
    /// as three fingertips touch, before the fourth lands. Two fingers that
    /// touch first and already move sideways would otherwise start a page
    /// swipe (swipe between pages with two fingers), which follows the
    /// fingers on its own once begun. Nobody scrolls with three fingertips;
    /// two and a resting thumb still scroll.
    var blocksScroll: Bool { tuning.enabled && (capturing || fingerCount >= 3) }

    // The contacts of the previous frame (fingers only), by id.
    private var previous: [Int32: TouchContact] = [:]
    private var tap = FourFingerTap()
    /// When each finger touched down.
    private var landed: [Int32: Double] = [:]
    /// Per gesture: where each finger was when it joined.
    private var anchors: [Int32: (x: Double, y: Double)] = [:]
    /// The hand's translation since the gesture became possible.
    private var tx = 0.0
    private var ty = 0.0
    /// The vertical travel with acceleration, which the quantizer steps on.
    private var vy = 0.0
    private var path = 0.0
    private var stagger = 0.0
    private var detent = 0.0
    /// Horizontal: the side the swipe started to (−1 left, +1 right),
    /// whether it is past the commit point, the last pull tick, and the
    /// fastest recent horizontal speed.
    private var skipSide = 1
    private var committed = false
    private var lastCrumble = 0.0
    /// How far towards the commit point (0…1), for the crumble's strength.
    private(set) var skipProgress = 0.0
    private var peakSpeed = 0.0
    private var peakTime = 0.0
    private var fewSince: Double?
    /// The hand's horizontal speed for flicks: the One Euro filter's
    /// derivative, with a cutoff high enough to follow a 30 ms flick.
    private var speedX = OneEuroFilter(minCutoff: 1.0, beta: 0.05, derivativeCutoff: 10)
    private var speedY = OneEuroFilter(minCutoff: 1.0, beta: 0.05, derivativeCutoff: 10)

    init(tuning: GestureTuning = GestureTuning(), model: IntentModel = .standard) {
        self.tuning = tuning
        self.model = model
    }

    /// Feeds one frame; returns the actions it triggers, in order.
    func process(_ frame: TouchFrame) -> [GestureAction] {
        let t = frame.t
        let touching = frame.contacts.filter(\.touching)
        let fingers = touching.filter { $0.major <= tuning.palmMajorMM }
        var current: [Int32: TouchContact] = [:]
        for f in fingers { current[f.id] = f }
        for id in current.keys where landed[id] == nil { landed[id] = t }
        for id in landed.keys where current[id] == nil { landed[id] = nil }

        // The hand's motion this frame: the median of the per-finger deltas.
        var dxs: [Double] = []
        var dys: [Double] = []
        for (id, f) in current {
            guard let p = previous[id] else { continue }
            dxs.append(f.x - p.x)
            dys.append(f.y - p.y)
        }
        let dx = dxs.isEmpty ? 0 : Self.median(dxs)
        let dy = dys.isEmpty ? 0 : Self.median(dys)
        previous = current
        fingerCount = current.count

        var actions: [GestureAction] = []
        let n = current.count
        switch phase {
        case .idle:
            guard tuning.enabled, n == 4, touching.count == 4 else { break }
            begin(at: t, fingers: current)

        case .possible:
            if touching.count >= 5 || touching.isEmpty {
                phase = touching.isEmpty ? .idle : .draining
                break
            }
            if ended(n: n, at: t) { phase = .draining; break }
            accumulate(dx: dx, dy: dy, at: t, fingers: current)
            decide(at: t, fingers: current, actions: &actions)

        case .vertical, .horizontal:
            if touching.isEmpty {
                if phase == .horizontal { release(at: t, actions: &actions) }
                phase = .idle
                break
            }
            accumulate(dx: dx, dy: dy, at: t, fingers: current)
            if phase == .vertical {
                quantize(actions: &actions)
            } else {
                slide(at: t, actions: &actions)
            }

        case .draining:
            if touching.isEmpty { phase = .idle }
        }
        if phase != .idle, touching.isEmpty { phase = .idle }
        if tap.process(at: t, fingers: current, touching: touching.count,
                       eligible: tuning.enabled && (phase == .idle || phase == .possible)) {
            actions.append(.playPause)
        }
        return actions
    }

    private func begin(at t: Double, fingers: [Int32: TouchContact]) {
        phase = .possible
        tx = 0
        ty = 0
        vy = 0
        path = 0
        detent = 0
        committed = false
        lastCrumble = t
        skipProgress = 0
        peakSpeed = 0
        peakTime = t
        fewSince = nil
        speedX.reset()
        _ = speedX.filter(0, at: t)
        speedY.reset()
        _ = speedY.filter(0, at: t)
        anchors = fingers.mapValues { ($0.x, $0.y) }
        let first = fingers.keys.compactMap { landed[$0] }.min() ?? t
        stagger = min(t - first, 0.5)
    }

    /// True once fewer than three fingers have touched for `endGrace`.
    private func ended(n: Int, at t: Double) -> Bool {
        if n >= 3 {
            fewSince = nil
            return false
        }
        if fewSince == nil { fewSince = t }
        return t - fewSince! >= tuning.endGrace
    }

    private func accumulate(dx: Double, dy: Double, at t: Double, fingers: [Int32: TouchContact]) {
        tx += dx
        ty += dy
        path += hypot(dx, dy)
        _ = speedX.filter(tx, at: t)
        _ = speedY.filter(ty, at: t)
        vy += dy * gain(speed: abs(speedY.speed))
        // A finger that joins later is anchored where it lands, shifted back
        // by the hand's travel so far.
        for (id, f) in fingers where anchors[id] == nil {
            anchors[id] = (f.x - tx, f.y - ty)
        }
    }

    private func decide(at t: Double, fingers: [Int32: TouchContact], actions: inout [GestureAction]) {
        let travel = hypot(tx, ty)
        guard travel >= tuning.lockMM else { return }
        let features = features(fingers: fingers, travel: travel)
        let p = model.probability(features)
        let deliberate = p >= model.threshold
        let ax = abs(tx)
        let ay = abs(ty)
        var axis: Phase?
        if ay >= tuning.axisRatio * ax {
            axis = .vertical
        } else if ax >= tuning.axisRatio * ay {
            axis = .horizontal
        } else if travel >= tuning.decideByMM {
            axis = ay >= ax ? .vertical : .horizontal
        }
        guard deliberate else {
            if travel >= tuning.decideByMM {
                onDecision?(IntentDecision(time: t, features: features, probability: p, accepted: false))
                phase = .draining
            }
            return
        }
        guard let axis else { return }
        onDecision?(IntentDecision(time: t, features: features, probability: p, accepted: true))
        phase = axis
        skipSide = tx < 0 ? -1 : 1
        if axis == .vertical {
            quantize(actions: &actions)
        } else {
            slide(at: t, actions: &actions)
        }
    }

    /// The intent features (IntentModel.featureNames) over the fingers that
    /// touch now, from where each joined.
    func features(fingers: [Int32: TouchContact], travel: Double) -> [Double] {
        let ids = fingers.keys.filter { anchors[$0] != nil }
        guard ids.count >= 2, travel > 0 else { return [0, 0, 0, 0, 0, stagger] }
        let ux = tx / travel
        let uy = ty / travel
        var displacements: [(x: Double, y: Double)] = []
        var anchorCX = 0.0
        var anchorCY = 0.0
        for id in ids {
            let a = anchors[id]!
            let f = fingers[id]!
            displacements.append((f.x - a.x, f.y - a.y))
            anchorCX += a.x
            anchorCY += a.y
        }
        let k = Double(ids.count)
        anchorCX /= k
        anchorCY /= k
        // Coherence: the length of the summed displacements over the sum of
        // their lengths, 1 when every finger moves the same way.
        let sumX = displacements.reduce(0) { $0 + $1.x }
        let sumY = displacements.reduce(0) { $0 + $1.y }
        let lengths = displacements.reduce(0) { $0 + hypot($1.x, $1.y) }
        let coherence = lengths > 0 ? hypot(sumX, sumY) / lengths : 0
        // Participation: the share of fingers that moved at least half the
        // hand's travel along its direction.
        let moving = displacements.filter { $0.x * ux + $0.y * uy >= travel / 2 }.count
        let participation = Double(moving) / 4
        // Pinch and rotation: the residual motion (each finger's minus the
        // mean) along and across the line from the hand's centre.
        let meanX = sumX / k
        let meanY = sumY / k
        var radial = 0.0
        var tangential = 0.0
        for (i, id) in ids.enumerated() {
            let a = anchors[id]!
            var ex = a.x - anchorCX
            var ey = a.y - anchorCY
            let r = hypot(ex, ey)
            guard r > 0.5 else { continue }
            ex /= r
            ey /= r
            let rx = displacements[i].x - meanX
            let ry = displacements[i].y - meanY
            radial += rx * ex + ry * ey
            tangential += rx * -ey + ry * ex
        }
        let scaleChange = abs(radial / k) / travel
        let rotation = abs(tangential / k) / travel
        let straightness = path > 0 ? min(travel / path, 1) : 1
        return [coherence, participation, scaleChange, rotation, straightness, stagger]
    }

    /// The acceleration curve: smoothstep from 1 to `accelMax`.
    func gain(speed: Double) -> Double {
        guard tuning.accelMax > 1, tuning.accelToSpeed > tuning.accelFromSpeed else { return 1 }
        let x = min(1, max(0, (speed - tuning.accelFromSpeed) / (tuning.accelToSpeed - tuning.accelFromSpeed)))
        return 1 + (tuning.accelMax - 1) * x * x * (3 - 2 * x)
    }

    private func quantize(actions: inout [GestureAction]) {
        let up: GestureAction = tuning.upIsLouder ? .volumeUp : .volumeDown
        let down: GestureAction = tuning.upIsLouder ? .volumeDown : .volumeUp
        while vy - detent >= tuning.stepMM {
            detent += tuning.stepMM
            actions.append(up)
        }
        while detent - vy >= tuning.stepMM {
            detent -= tuning.stepMM
            actions.append(down)
        }
    }

    private func slide(at t: Double, actions: inout [GestureAction]) {
        let speed = abs(speedX.speed)
        if speed >= peakSpeed || t - peakTime > 0.15 {
            peakSpeed = speed
            peakTime = t
        }
        // Travel towards the side the swipe started to; back past the start
        // is nothing.
        let distance = max(0, tx * Double(skipSide))
        skipProgress = min(1, distance / tuning.trackMM)
        if committed {
            if distance < tuning.trackMM - tuning.uncommitMM {
                committed = false
                lastCrumble = t
                actions.append(.skipUncommit)
            }
            return
        }
        if distance >= tuning.trackMM {
            committed = true
            actions.append(.skipCommit)
            return
        }
        // The crumble runs on the frames' clock, which ticks on while the
        // fingers rest; it starts after the first millimetre.
        guard distance >= 1 else { return }
        if t - lastCrumble >= tuning.crumbleInterval {
            lastCrumble = t
            actions.append(.skipTick)
        }
    }

    /// The fingers lifted: skips when committed, or after a flick.
    private func release(at t: Double, actions: inout [GestureAction]) {
        let along = tx * Double(skipSide)
        let flicked = along >= tuning.flickMM && peakSpeed >= tuning.flickSpeed && t - peakTime <= 0.15
            && (speedX.speed * Double(skipSide) > 0 || abs(speedX.speed) < tuning.flickSpeed / 4)
        guard committed || flicked else { return }
        actions.append((skipSide < 0) == tuning.leftIsNext ? .nextTrack : .previousTrack)
    }

    static func median(_ values: [Double]) -> Double {
        let s = values.sorted()
        let m = s.count / 2
        return s.count % 2 == 1 ? s[m] : (s[m - 1] + s[m]) / 2
    }
}

// MARK: - Training

/// Fits IntentModel to recorded traces: every intent decision in a recording
/// whose file name starts with "swipe" is a deliberate swipe, every one in
/// any other recording is not. Standardized features, L2-regularized
/// logistic regression by gradient descent.
enum IntentTraining {
    struct Sample {
        var features: [Double]
        var label: Double
        var source: String
    }

    /// Every decision the recognizer reaches in `frames` (each 4-finger
    /// episode's first; the model is permissive so negatives are seen too).
    static func samples(frames: [TouchFrame], label: Double, source: String, tuning: GestureTuning) -> [Sample] {
        var permissive = IntentModel.standard
        permissive.threshold = 0
        let recognizer = GestureRecognizer(tuning: tuning, model: permissive)
        var samples: [Sample] = []
        recognizer.onDecision = { samples.append(Sample(features: $0.features, label: label, source: source)) }
        for frame in frames { _ = recognizer.process(frame) }
        return samples
    }

    static func fit(_ samples: [Sample], lambda: Double = 0.01, steps: Int = 4000, rate: Double = 0.5) -> IntentModel {
        let n = IntentModel.featureNames.count
        let count = Double(samples.count)
        var mean = [Double](repeating: 0, count: n)
        var scale = [Double](repeating: 1, count: n)
        for i in 0..<n {
            let column = samples.map { $0.features[i] }
            mean[i] = column.reduce(0, +) / count
            let variance = column.reduce(0) { $0 + ($1 - mean[i]) * ($1 - mean[i]) } / count
            scale[i] = variance > 1e-9 ? sqrt(variance) : 1
        }
        let xs = samples.map { s in (0..<n).map { (s.features[$0] - mean[$0]) / scale[$0] } }
        // Balance the classes, so a few negatives still count.
        let positives = samples.filter { $0.label == 1 }.count
        let negatives = samples.count - positives
        let weightOf = { (label: Double) -> Double in
            label == 1 ? count / (2 * Double(max(positives, 1))) : count / (2 * Double(max(negatives, 1)))
        }
        var w = [Double](repeating: 0, count: n)
        var b = 0.0
        for _ in 0..<steps {
            var gw = [Double](repeating: 0, count: n)
            var gb = 0.0
            for (x, s) in zip(xs, samples) {
                var z = b
                for i in 0..<n { z += w[i] * x[i] }
                let p = 1 / (1 + exp(-z))
                let e = (p - s.label) * weightOf(s.label)
                for i in 0..<n { gw[i] += e * x[i] }
                gb += e
            }
            for i in 0..<n { w[i] -= rate * (gw[i] / count + lambda * w[i]) }
            b -= rate * gb / count
        }
        return IntentModel(mean: mean, scale: scale, weights: w, bias: b, threshold: 0.5,
                           source: "trained on \(positives) swipes and \(negatives) other motions")
    }
}

// MARK: - Self-test

enum GestureSelfTest {
    /// Synthetic hands: four fingers 18 mm apart around (78, 40), moved by
    /// `motion(progress)` over `duration` at 100 Hz.
    struct Hand {
        var fingers = 4
        var thumb = false
        var duration = 0.4
        var jitter = 0.0
        /// Seconds between each finger's landing.
        var stagger = 0.0
        /// Lifts finger 1 for 30 ms halfway through.
        var lift = false
        /// From 40 % of the motion on, only this many fingers touch (0: all).
        var liftTo = 0
        var motion: (Double) -> (dx: Double, dy: Double, scale: Double, angle: Double)
    }

    static func frames(_ hand: Hand, seed: UInt64 = 1) -> [TouchFrame] {
        var rng = SplitMix(seed: seed)
        let base: [(Double, Double)] = [(51, 38), (69, 44), (87, 44), (105, 38), (60, 24)]
        let steps = Int(hand.duration * 100)
        var frames: [TouchFrame] = []
        let landing = hand.stagger * Double(hand.fingers - 1)
        let total = steps + Int(landing * 100) + 10
        for k in 0...total {
            let t = Double(k) / 100
            let moving = max(0, min(1, (t - landing) / hand.duration))
            let m = hand.motion(moving)
            var contacts: [TouchContact] = []
            for i in 0..<hand.fingers where t >= Double(i) * hand.stagger {
                if hand.lift, i == 1, abs(moving - 0.5) < 0.04 { continue }
                if hand.liftTo > 0, i >= hand.liftTo, moving > 0.4 { continue }
                let (bx, by) = base[i]
                let cx = 78.0
                let cy = 40.0
                let rx = (bx - cx) * m.scale
                let ry = (by - cy) * m.scale
                let x = cx + rx * cos(m.angle) - ry * sin(m.angle) + m.dx + rng.noise(hand.jitter)
                let y = cy + rx * sin(m.angle) + ry * cos(m.angle) + m.dy + rng.noise(hand.jitter)
                contacts.append(TouchContact(id: Int32(i + 1), state: 4, x: x, y: y, size: 1, major: 9, minor: 8))
            }
            if hand.thumb {
                contacts.append(TouchContact(id: 9, state: 4, x: 60, y: 12, size: 2, major: 16, minor: 11))
            }
            frames.append(TouchFrame(t: t, contacts: contacts))
        }
        frames.append(TouchFrame(t: Double(total + 1) / 100, contacts: []))
        return frames
    }

    struct SplitMix {
        var seed: UInt64
        mutating func next() -> Double {
            seed &+= 0x9E37_79B9_7F4A_7C15
            var z = seed
            z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
            z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
            return Double((z ^ (z >> 31)) >> 11) / Double(1 << 53)
        }

        mutating func noise(_ amplitude: Double) -> Double { amplitude == 0 ? 0 : (next() * 2 - 1) * amplitude }
    }

    /// The cases' step counts assume 7 mm steps without acceleration.
    static var tuning: GestureTuning {
        var tuning = GestureTuning()
        tuning.stepMM = 7
        tuning.accelMax = 1
        return tuning
    }

    static func run(_ hand: Hand, seed: UInt64 = 1, tuning: GestureTuning = tuning) -> (actions: [GestureAction], capturedAtEnd: Bool) {
        let recognizer = GestureRecognizer(tuning: tuning)
        var actions: [GestureAction] = []
        for frame in frames(hand, seed: seed) { actions += recognizer.process(frame) }
        return (actions.filter { !$0.isFeedback }, recognizer.capturing)
    }

    static func run() -> Bool {
        let up = { (p: Double) in (0.0, 40 * p, 1.0, 0.0) }
        let still = { (_: Double) in (0.0, 0.0, 1.0, 0.0) }
        let cases: [(String, Hand, (([GestureAction]) -> Bool))] = [
            ("quick four-finger tap: play/pause once",
             Hand(duration: 0.06, jitter: 0.3, stagger: 0.01, motion: still), { $0 == [.playPause] }),
            ("three-finger tap: nothing", Hand(fingers: 3, duration: 0.06, motion: still), { $0.isEmpty }),
            ("four-finger tap with a thumb: nothing",
             Hand(thumb: true, duration: 0.06, motion: still), { $0.isEmpty }),
            ("four-finger tap with slow landing: nothing",
             Hand(duration: 0.02, stagger: 0.035, motion: still), { $0.isEmpty }),
            ("small, quick pinch: nothing",
             Hand(duration: 0.1, motion: { (0, 0, 1 - 0.15 * $0, 0) }), { $0.isEmpty }),
            ("swipe up 40 mm: 5 steps up", Hand(motion: up), { $0 == Array(repeating: .volumeUp, count: 5) }),
            ("swipe down 30 mm: 4 steps down", Hand(motion: { (0, -30 * $0, 1, 0) }),
             { $0 == Array(repeating: .volumeDown, count: 4) }),
            ("noisy, staggered, a finger lifting: 5 steps up",
             Hand(jitter: 0.3, stagger: 0.03, lift: true, motion: up), { $0 == Array(repeating: .volumeUp, count: 5) }),
            ("swipe up 40 mm, down to one finger at 16 mm: 5 steps up",
             Hand(liftTo: 1, motion: up), { $0 == Array(repeating: .volumeUp, count: 5) }),
            ("four fingers and a thumb: nothing", Hand(thumb: true, motion: up), { $0.isEmpty }),
            ("up 36 then back 20: 5 up, 2 down",
             Hand(duration: 0.8, motion: { p in (0, p < 0.5 ? 72 * p : 36 - 40 * (p - 0.5), 1, 0) }),
             { $0 == Array(repeating: .volumeUp, count: 5) + Array(repeating: .volumeDown, count: 2) }),
            ("swipe right 30 mm: next track", Hand(motion: { (30 * $0, 0, 1, 0) }), { $0 == [.nextTrack] }),
            ("swipe left 30 mm: previous track", Hand(motion: { (-30 * $0, 0, 1, 0) }), { $0 == [.previousTrack] }),
            ("swipe right 30 mm and back to 6: nothing",
             Hand(duration: 0.8, motion: { p in (p < 0.5 ? 60 * p : 30 - 48 * (p - 0.5), 0, 1, 0) }), { $0.isEmpty }),
            ("quick flick right 10 mm: next track", Hand(duration: 0.03, motion: { (10 * $0, 0, 1, 0) }),
             { $0 == [.nextTrack] }),
            ("slow drift right 10 mm: nothing", Hand(duration: 1.0, motion: { (10 * $0, 0, 1, 0) }), { $0.isEmpty }),
            ("pinch: nothing", Hand(motion: { (0, 0, 1 - 0.6 * $0, 0) }), { $0.isEmpty }),
            ("rotation: nothing", Hand(motion: { (0, 0, 1, 0.9 * $0) }), { $0.isEmpty }),
            ("three fingers and a resting thumb: nothing", Hand(fingers: 3, thumb: true, motion: up), { $0.isEmpty }),
            ("two fingers: nothing", Hand(fingers: 2, motion: up), { $0.isEmpty }),
            ("five fingers: nothing", Hand(fingers: 5, motion: up), { $0.isEmpty }),
            ("four fingers resting, jitter 1 mm: nothing",
             Hand(duration: 1.0, jitter: 1.0, motion: { _ in (0, 0, 1, 0) }), { $0.isEmpty }),
            ("diagonal (40°) 30 mm: one axis only", Hand(motion: { (23 * $0, 19.3 * $0, 1, 0) }),
             { a in a == [.nextTrack] || (!a.isEmpty && a.allSatisfy { $0 == .volumeUp }) }),
        ]
        var passed = true
        for (name, hand, expect) in cases {
            for seed: UInt64 in 1...5 {
                let (actions, captured) = run(hand, seed: seed)
                if !expect(actions) || captured {
                    print("trackpad gestures: FAIL \(name) (seed \(seed)): \(actions.map(\.rawValue))\(captured ? ", still capturing" : "")")
                    passed = false
                    break
                }
            }
        }
        // Acceleration: slow travel steps once per 3 mm, a flick sweeps the
        // range (32 steps) in 25 mm.
        let slow = run(Hand(duration: 1.0, jitter: 0.1, motion: { (0, 30 * $0, 1, 0) }), tuning: GestureTuning()).actions
        let flick = run(Hand(duration: 0.1, jitter: 0.1, motion: { (0, -25 * $0, 1, 0) }), tuning: GestureTuning()).actions
        if slow.count != 10 || slow.contains(.volumeDown) || flick.count < 32 || flick.contains(.volumeUp) {
            print("trackpad gestures: FAIL acceleration (slow 30 mm: \(slow.count) steps, flick 25 mm: \(flick.count))")
            passed = false
        }
        // The skip's haptics: crumble ticks, then one commit, then nothing
        // until the lift; resting short of the commit point crumbles on,
        // faster nearer it; going back uncommits and crumbles again.
        let feel = { (hand: Hand) -> [GestureAction] in
            let recognizer = GestureRecognizer(tuning: GestureTuning())
            return frames(hand).flatMap { recognizer.process($0) }
        }
        let over = feel(Hand(duration: 0.6, motion: { (30 * $0, 0, 1, 0) }))
        let back = feel(Hand(duration: 0.8, motion: { p in (p < 0.5 ? 60 * p : 30 - 56 * (p - 0.5), 0, 1, 0) }))
        // 1 s resting at 4 mm, then 1 s at 12 mm.
        let restNear = feel(Hand(duration: 2.2, motion: { p in (p < 0.05 ? 80 * p : p < 0.5 ? 4 : 12, 0, 1, 0) }))
        // Right 8 mm, then left 30: the ticks fade, none past the start, no
        // skip either way.
        let turned = GestureRecognizer(tuning: GestureTuning())
        var turnedActions: [GestureAction] = []
        var ticksPastStart = 0
        for frame in frames(Hand(duration: 1.0, motion: { p in (p < 0.25 ? 32 * p : 8 - 50 * (p - 0.25), 0, 1, 0) })) {
            let actions = turned.process(frame)
            turnedActions += actions
            let x = frame.contacts.first.map { $0.x - 51 } ?? 0
            if x < -1 { ticksPastStart += actions.filter { $0 == .skipTick }.count }
        }
        if turnedActions.contains(where: { $0 != .skipTick }) || ticksPastStart > 0 {
            print("trackpad gestures: FAIL turning back (\(turnedActions.map(\.rawValue)), \(ticksPastStart) ticks past the start)")
            passed = false
        }
        let ticks = over.prefix { $0 == .skipTick }.count
        let restTicks = restNear.filter { $0 == .skipTick }.count
        if ticks < 3 || Array(over.dropFirst(ticks)) != [.skipCommit, .nextTrack]
            || back.filter({ $0 == .skipCommit }).count != 1 || back.filter({ $0 == .skipUncommit }).count != 1
            || back.contains(.nextTrack) || !back.drop(while: { $0 != .skipUncommit }).contains(.skipTick)
            || restTicks < 15 || restNear.contains(.skipCommit) {
            print("trackpad gestures: FAIL skip haptics (over: \(over.map(\.rawValue)), back: \(back.map(\.rawValue)), resting: \(restTicks) ticks)")
            passed = false
        }
        // The scroll is captured while four fingers touch, not with two.
        let capture = GestureRecognizer()
        var during = false
        for frame in frames(Hand(motion: up)) where !frame.contacts.isEmpty {
            _ = capture.process(frame)
            during = during || capture.capturing
        }
        let scroll = GestureRecognizer()
        var twoCaptured = false
        for frame in frames(Hand(fingers: 2, thumb: true, motion: up)) {
            _ = scroll.process(frame)
            twoCaptured = twoCaptured || scroll.blocksScroll
        }
        let three = GestureRecognizer()
        var threeBlocked = false
        for frame in frames(Hand(fingers: 3, motion: up)) {
            _ = three.process(frame)
            threeBlocked = threeBlocked || three.blocksScroll
        }
        var off = GestureTuning()
        off.enabled = false
        let disabled = GestureRecognizer(tuning: off)
        var disabledBlocked = false
        for frame in frames(Hand(motion: up)) {
            _ = disabled.process(frame)
            disabledBlocked = disabledBlocked || disabled.blocksScroll
        }
        if !during || twoCaptured || !threeBlocked || disabledBlocked {
            print("trackpad gestures: FAIL capture (four fingers: \(during), two and a thumb: \(twoCaptured), three: \(threeBlocked), disabled: \(disabledBlocked))")
            passed = false
        }
        // Training separates swipes from pinches and thumb-assisted motions.
        var samples: [IntentTraining.Sample] = []
        for seed: UInt64 in 1...6 {
            for hand in [Hand(jitter: 0.3, motion: up), Hand(jitter: 0.3, motion: { (-30 * $0, 0, 1, 0) })] {
                samples += IntentTraining.samples(frames: frames(hand, seed: seed), label: 1, source: "swipe", tuning: GestureTuning())
            }
            for hand in [Hand(jitter: 0.3, motion: { (0, 20 * $0, 1, 0.9 * $0) }), Hand(jitter: 0.3, motion: { (0, 16 * $0, 1 - 0.5 * $0, 0) })] {
                samples += IntentTraining.samples(frames: frames(hand, seed: seed), label: 0, source: "other", tuning: GestureTuning())
            }
        }
        let model = IntentTraining.fit(samples)
        let correct = samples.filter { (model.probability($0.features) >= 0.5) == ($0.label == 1) }.count
        if samples.count < 20 || correct != samples.count || !model.valid {
            print("trackpad gestures: FAIL training (\(correct)/\(samples.count) correct)")
            passed = false
        }
        if passed {
            print("trackpad gestures: \(cases.count) synthetic hands × 5 seeds recognized, scroll stopped for three or more fingertips, training separates \(samples.count) samples")
        }
        return passed
    }
}
