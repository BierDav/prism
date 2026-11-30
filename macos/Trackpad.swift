// Four-finger trackpad gestures for the media: tap to play or pause; swipe
// up or down for the volume, or left or right for the next or previous
// track. Each step and skip clicks the trackpad's
// haptic engine, and the scroll the fingers would cause is swallowed.
// TrackpadGestures.swift recognizes; this is the Mac around it:
//
// - The contacts come from MultitouchSupport.framework (private, loaded at
//   run time): every trackpad's raw frames, about 90 a second, each with
//   every contact's position, ellipse and state. The devices are opened
//   again after a wake and when a trackpad comes or goes.
// - A session event tap drops the trackpad's (continuous) scroll events
//   while a recognizer captures, including the momentum after; a scroll
//   already running when four fingers land gets an ended event, so no view
//   is left mid-scroll. Needs Accessibility; the app asks once and retries.
// - The volume is set on the default output device (CoreAudio's virtual
//   main volume) in steps of `volumeStep`, finer than the volume keys'
//   1/16, which synthesized keys can't make finer (⇧⌥ is ignored on them),
//   without a HUD: the haptics say it. With a `volumeStep` of 1/16, or a
//   device without a settable volume, they are the volume keys and the
//   system's HUD. The track is the media keys NEXT and PREVIOUS, so the Now
//   Playing app gets the skip.
// - Haptics: the trackpad's actuator (MTActuator), a light click per volume
//   step, a firm one per skip and at the volume's ends; NSHapticFeedbackManager
//   if the actuator can't be opened.
//
// `~/Library/Application Support/Prism/trackpad.json` overrides the tuning
// (GestureTuning's keys); `trackpad-intent.json` there is the intent model
// `trackpad-train` fitted. Both are read again when they change.

import AppKit
import CoreAudio
import IOKit
import os

/// MultitouchSupport.framework's C API.
enum Multitouch {
    typealias Device = UnsafeMutableRawPointer
    typealias FrameCallback = @convention(c) (Device?, UnsafeMutableRawPointer?, Int32, Double, Int32) -> Int32

    private static let handle = dlopen("/System/Library/PrivateFrameworks/MultitouchSupport.framework/MultitouchSupport", RTLD_NOW)

    private static func symbol<T>(_ name: String, as _: T.Type) -> T? {
        guard let handle, let pointer = dlsym(handle, name) else { return nil }
        return unsafeBitCast(pointer, to: T.self)
    }

    static let createList = symbol("MTDeviceCreateList", as: (@convention(c) () -> Unmanaged<CFArray>?).self)
    static let register = symbol("MTRegisterContactFrameCallback", as: (@convention(c) (Device, FrameCallback) -> Void).self)
    static let unregister = symbol("MTUnregisterContactFrameCallback", as: (@convention(c) (Device, FrameCallback) -> Void).self)
    static let start = symbol("MTDeviceStart", as: (@convention(c) (Device, Int32) -> Int32).self)
    static let dimensions = symbol(
        "MTDeviceGetSensorSurfaceDimensions",
        as: (@convention(c) (Device, UnsafeMutablePointer<Int32>, UnsafeMutablePointer<Int32>) -> Int32).self)
    static let deviceID = symbol("MTDeviceGetDeviceID", as: (@convention(c) (Device, UnsafeMutablePointer<UInt64>) -> Int32).self)
    static let builtIn = symbol("MTDeviceIsBuiltIn", as: (@convention(c) (Device) -> Bool).self)
    static let actuatorCreate = symbol("MTActuatorCreateFromDeviceID", as: (@convention(c) (UInt64) -> Unmanaged<CFTypeRef>?).self)
    static let actuatorOpen = symbol("MTActuatorOpen", as: (@convention(c) (CFTypeRef) -> Int32).self)
    static let actuatorClose = symbol("MTActuatorClose", as: (@convention(c) (CFTypeRef) -> Int32).self)
    static let actuate = symbol("MTActuatorActuate", as: (@convention(c) (CFTypeRef, Int32, UInt32, Float, Float) -> Int32).self)

    static var available: Bool {
        createList != nil && register != nil && start != nil && dimensions != nil
    }

    /// The contacts of a frame. MTTouch is 96 bytes: frame (Int32),
    /// timestamp (Double, at 8), path index (16), state (20), finger and hand
    /// (24, 28), normalized position and velocity (32–44, Float, y up), zTotal
    /// (48), angle (56), major and minor axis (60, 64), position in mm and its
    /// velocity (68–80), zDensity (92).
    static func contacts(_ touches: UnsafeMutableRawPointer?, count: Int32, width: Double, height: Double) -> [TouchContact] {
        guard let touches, count > 0 else { return [] }
        return (0..<Int(count)).map { i in
            let t = touches + i * 96
            return TouchContact(
                id: t.load(fromByteOffset: 16, as: Int32.self),
                state: t.load(fromByteOffset: 20, as: Int32.self),
                x: Double(t.load(fromByteOffset: 32, as: Float.self)) * width,
                y: Double(t.load(fromByteOffset: 36, as: Float.self)) * height,
                size: Double(t.load(fromByteOffset: 48, as: Float.self)),
                major: Double(t.load(fromByteOffset: 60, as: Float.self)),
                minor: Double(t.load(fromByteOffset: 64, as: Float.self)))
        }
    }
}

/// The open trackpads, by device pointer, for the C callback (which carries
/// no context). Every access holds `lock`.
final class TrackpadDevices: @unchecked Sendable {
    struct Entry {
        var width: Double
        var height: Double
        var deviceID: UInt64
        var builtIn: Bool
        var recognizer: GestureRecognizer?
    }

    static let shared = TrackpadDevices()
    let lock = NSLock()
    var entries: [Multitouch.Device: Entry] = [:]
    /// Every device object opened so far, by its hardware ID, with the list
    /// that retains it. A reopen uses the same object again: each new
    /// object started keeps a thread of its own (MTDeviceStop would end it,
    /// but after it no frames came again, macOS 27).
    private var known: [UInt64: (device: Multitouch.Device, list: CFArray)] = [:]
    /// Lists of forgotten objects, kept until their callbacks are gone.
    private var retired: [CFArray] = []
    /// Gets every frame, with the device's entry (the lock held).
    var onFrame: ((Multitouch.Device, inout Entry, TouchFrame) -> Void)?

    static let callback: Multitouch.FrameCallback = { device, touches, count, timestamp, _ in
        guard let device else { return 0 }
        let devices = TrackpadDevices.shared
        devices.lock.lock()
        defer { devices.lock.unlock() }
        guard var entry = devices.entries[device] else { return 0 }
        let frame = TouchFrame(
            t: timestamp,
            contacts: Multitouch.contacts(touches, count: count, width: entry.width, height: entry.height))
        devices.onFrame?(device, &entry, frame)
        devices.entries[device] = entry
        return 0
    }

    /// Opens every trackpad there is now, with new recognizers, and lets go
    /// of those gone. Returns how many.
    @discardableResult
    func open(recognizer: () -> GestureRecognizer?) -> Int {
        close()
        retired = []
        guard Multitouch.available, let list = Multitouch.createList?()?.takeRetainedValue() else { return 0 }
        var opened: [Multitouch.Device: Entry] = [:]
        var present = Set<UInt64>()
        for index in 0..<CFArrayGetCount(list) {
            guard let raw = CFArrayGetValueAtIndex(list, index) else { continue }
            var device = UnsafeMutableRawPointer(mutating: raw)
            var id: UInt64 = 0
            _ = Multitouch.deviceID?(device, &id)
            if id != 0, let old = known[id] {
                device = old.device
            } else if id != 0 {
                known[id] = (device, list)
            } else {
                retired.append(list)
            }
            present.insert(id)
            var width: Int32 = 0
            var height: Int32 = 0
            _ = Multitouch.dimensions?(device, &width, &height)
            guard width > 0, height > 0 else { continue }
            opened[device] = Entry(
                width: Double(width) / 100, height: Double(height) / 100, deviceID: id,
                builtIn: Multitouch.builtIn?(device) ?? false, recognizer: recognizer())
        }
        known = known.filter { present.contains($0.key) }
        lock.lock()
        entries = opened
        lock.unlock()
        // Starting a started object again adds nothing, and after a wake it
        // makes sure the frames come.
        for device in opened.keys {
            Multitouch.register?(device, Self.callback)
            _ = Multitouch.start?(device, 0)
        }
        return opened.count
    }

    /// A trackpad came or went: the next open starts new objects, as a
    /// trackpad back under the same ID may be a new service whose old
    /// object stays silent. (A wake alone reuses them.) Every trackpad's
    /// old object keeps its thread, one per trackpad per such event; with
    /// Bluetooth multitouch devices reconnecting after wakes they add up,
    /// which this Mac (built-in trackpad only) doesn't have.
    func forget() {
        retired += known.values.map(\.list)
        known = [:]
    }

    func close() {
        lock.lock()
        let devices = Array(entries.keys)
        entries = [:]
        lock.unlock()
        for device in devices {
            Multitouch.unregister?(device, Self.callback)
        }
    }
}

/// The trackpad's haptic engine.
final class TrackpadHaptics: @unchecked Sendable {
    enum Kind: Hashable {
        /// A volume step, at the volume `level` (0…1) it set, nil unknown:
        /// faint near 0 %, stronger towards 100 %. Waveform 6 has a floor
        /// (strength 0), so the lowest third swells on the fainter waveform
        /// 3 up to it, and waveform 6 takes over from there up to 0.68.
        case step(level: Double?)
        /// The volume arriving at 0 % or 100 %: the commit's spring.
        case end
        /// A pull tick towards the skip's commit point, `progress` (0…1) of
        /// the way (its rate is the recognizer's).
        case crumble(progress: Double)
        /// Crossing the commit point: an approving da-DUM (Android's
        /// POSITIVE_CONFIRMATION: a TICK, then a CLICK 52 ms later; 90 ms
        /// here, as the actuator drops pulses closer than about 60 ms),
        /// clearly above the soft pull ticks. The swelling pull ticks load a
        /// spring and the DUM releases it: after it the spring bounces once,
        /// 70 ms later (its period, above the actuator's limit), softer. The
        /// DUM sits between 0.68 (too soft) and 0.76 (rings); a second,
        /// fainter bounce was too many. (Waveform 5 for the DUM was tried
        /// and reverted.)
        case commit
        /// Crossing back: the commit mirrored, a falling DUM-da (a single
        /// hard click felt wrong).
        case uncommit

        /// Its pulses: delay (s), strength (about 0…1, `actuationParameter`)
        /// and waveform. The pull ticks are waveform 3, the faintest the
        /// owner could feel in a comparison of steady textures (waveform 6
        /// had a floor at 12: "no difference"). From Android's
        /// notification swipe their scale is 0.2 · progress^1.27, perceived
        /// as its ^(1/0.89), so ∝ progress^1.427: here from −0.2 up to 0,
        /// waveform 3's feel in the comparison.
        var pulses: [(delay: TimeInterval, strength: Double, waveform: Int32)] {
            switch self {
            case let .step(level):
                let level = min(1, max(0, level ?? 0.6))
                return level < 0.3 ? [(0, -0.2 + 0.2 * level / 0.3, 3)] : [(0, 0.68 * (level - 0.3) / 0.7, 6)]
            case .end, .commit:
                return [(0, 0.4, 6), (0.09, 0.72, 6), (0.16, 0.3, 6)]
            case .uncommit:
                return [(0, 0.72, 6), (0.09, 0.5, 6)]
            case let .crumble(progress):
                return [(0, -0.2 + 0.2 * pow(min(1, max(0, progress)), 1.427), 3)]
            }
        }

        /// MTActuatorActuate's last parameter is an inverse strength,
        /// measured with ramps on the owner's MacBook Pro: 12 barely there,
        /// 2 the volume tick, 0.3 hard (the other float does nothing). Over
        /// 0.8 the trackpad rings like a speaker, so that is the ceiling;
        /// below 0 is fainter still (the pull ticks start there).
        static func actuationParameter(_ strength: Double) -> Float {
            Float(12 * pow(0.3 / 12, min(0.8, max(-0.2, strength))))
        }

        /// Kinds that come at most every so often: a fast flick would blur
        /// the volume ticks; the spring at the volume's end is not repeated
        /// while it plays.
        var spacing: (key: Int, seconds: TimeInterval)? {
            switch self {
            case .step: (0, 0.025)
            case .end: (1, 0.3)
            default: nil
            }
        }
    }

    /// Plays the later pulses of a pattern.
    private let queue = DispatchQueue(label: "at.quickme.fleet.prism.haptics")

    private let lock = NSLock()
    private var actuators: [UInt64: CFTypeRef] = [:]
    private var last: [Int: TimeInterval] = [:]
    private let log = Logger(subsystem: "at.quickme.fleet.prism", category: "trackpad")

    func play(_ kind: Kind, deviceID: UInt64) {
        if let spacing = kind.spacing {
            let now = ProcessInfo.processInfo.systemUptime
            lock.lock()
            let early = now - (last[spacing.key] ?? 0) < spacing.seconds
            if !early { last[spacing.key] = now }
            lock.unlock()
            guard !early else { return }
        }
        let pulses = kind.pulses
        let actuator = actuator(deviceID)
        let result = actuator.flatMap {
            Multitouch.actuate?($0, pulses[0].waveform, 0, 0, Kind.actuationParameter(pulses[0].strength))
        }
        if let actuator, result == 0 {
            for pulse in pulses.dropFirst() {
                queue.asyncAfter(deadline: .now() + pulse.delay) {
                    _ = Multitouch.actuate?(actuator, pulse.waveform, 0, 0, Kind.actuationParameter(pulse.strength))
                }
            }
            return
        }
        log.error("trackpad haptic: the actuator failed (\(result.map(String.init) ?? "not open", privacy: .public)); NSHapticFeedbackManager instead")
        DispatchQueue.main.async {
            if case .step = kind {
                NSHapticFeedbackManager.defaultPerformer.perform(.levelChange, performanceTime: .now)
            } else {
                NSHapticFeedbackManager.defaultPerformer.perform(.generic, performanceTime: .now)
            }
        }
    }

    func play(waveform: Int32, a: Float = 0, b: Float = 2, deviceID: UInt64) -> Bool {
        guard let actuator = actuator(deviceID) else { return false }
        return Multitouch.actuate?(actuator, waveform, 0, a, b) == 0
    }

    private func actuator(_ deviceID: UInt64) -> CFTypeRef? {
        lock.lock()
        defer { lock.unlock() }
        if let actuator = actuators[deviceID] { return actuator }
        guard let actuator = Multitouch.actuatorCreate?(deviceID)?.takeRetainedValue(),
              Multitouch.actuatorOpen?(actuator) == 0 else { return nil }
        actuators[deviceID] = actuator
        return actuator
    }

    func closeAll() {
        lock.lock()
        defer { lock.unlock() }
        for actuator in actuators.values { _ = Multitouch.actuatorClose?(actuator) }
        actuators = [:]
    }
}

enum MediaKeys {
    /// NX_KEYTYPE_*.
    static let soundUp: Int32 = 0
    static let soundDown: Int32 = 1
    static let next: Int32 = 17
    static let previous: Int32 = 18

    /// A media key press, as the keyboard's: a system-defined event (subtype
    /// 8, NX_SUBTYPE_AUX_CONTROL_BUTTONS) down, then up.
    static func press(_ key: Int32) {
        for down in [true, false] {
            let state = down ? 0xA : 0xB
            let event = NSEvent.otherEvent(
                with: .systemDefined, location: .zero,
                modifierFlags: NSEvent.ModifierFlags(rawValue: UInt(state << 8)),
                timestamp: ProcessInfo.processInfo.systemUptime, windowNumber: 0, context: nil,
                subtype: 8, data1: Int(key) << 16 | state << 8, data2: -1)
            event?.cgEvent?.post(tap: .cghidEventTap)
        }
    }

    static func press(_ action: GestureAction) {
        switch action {
        case .volumeUp: press(soundUp)
        case .volumeDown: press(soundDown)
        case .nextTrack: press(next)
        case .previousTrack: press(previous)
        case .playPause, .skipTick, .skipCommit, .skipUncommit: break
        }
    }

    private static func outputDevice() -> AudioObjectID? {
        var device = AudioObjectID(kAudioObjectUnknown)
        var size = UInt32(MemoryLayout<AudioObjectID>.size)
        var address = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDefaultOutputDevice,
            mScope: kAudioObjectPropertyScopeGlobal, mElement: kAudioObjectPropertyElementMain)
        guard AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &address, 0, nil, &size, &device) == noErr,
              device != kAudioObjectUnknown else { return nil }
        return device
    }

    /// kAudioHardwareServiceDeviceProperty_VirtualMainVolume ('vmvc'): the
    /// volume the volume keys and Control Center set.
    private static var volumeAddress: AudioObjectPropertyAddress {
        AudioObjectPropertyAddress(
            mSelector: 0x766D_7663, mScope: kAudioDevicePropertyScopeOutput, mElement: kAudioObjectPropertyElementMain)
    }

    private static var muteAddress: AudioObjectPropertyAddress {
        AudioObjectPropertyAddress(
            mSelector: kAudioDevicePropertyMute, mScope: kAudioDevicePropertyScopeOutput, mElement: kAudioObjectPropertyElementMain)
    }

    /// The default output device's volume (0…1) and whether it is muted;
    /// nil when it has no volume (HDMI, some interfaces).
    static func outputVolume() -> (volume: Float, muted: Bool)? {
        guard let device = outputDevice() else { return nil }
        var volume: Float32 = 0
        var size = UInt32(MemoryLayout<Float32>.size)
        var address = volumeAddress
        guard AudioObjectGetPropertyData(device, &address, 0, nil, &size, &volume) == noErr else { return nil }
        var muted: UInt32 = 0
        size = UInt32(MemoryLayout<UInt32>.size)
        address = muteAddress
        _ = AudioObjectGetPropertyData(device, &address, 0, nil, &size, &muted)
        return (volume, muted != 0)
    }

    /// Moves the output volume by `delta` onto the grid of its size (so steps
    /// land on round values) and unmutes when it goes up. Returns the new
    /// volume; nil when the device's volume can't be set.
    static func stepVolume(by delta: Double) -> (old: Double, new: Double)? {
        guard delta != 0, let device = outputDevice(), let (current, muted) = outputVolume() else { return nil }
        var address = volumeAddress
        var settable: DarwinBoolean = false
        guard AudioObjectIsPropertySettable(device, &address, &settable) == noErr, settable.boolValue else { return nil }
        let step = abs(delta)
        let grid = (Double(current) / step).rounded() * step
        // From between two grid points, the first step goes to the next one.
        let base = abs(grid - Double(current)) < step / 4 ? grid : (delta > 0 ? floor(Double(current) / step) * step : ceil(Double(current) / step) * step)
        let target = min(1, max(0, base + delta))
        var value = Float32(target)
        guard AudioObjectSetPropertyData(device, &address, 0, nil, UInt32(MemoryLayout<Float32>.size), &value) == noErr else {
            return nil
        }
        if delta > 0, muted {
            var unmute: UInt32 = 0
            address = muteAddress
            _ = AudioObjectSetPropertyData(device, &address, 0, nil, UInt32(MemoryLayout<UInt32>.size), &unmute)
        }
        return (Double(current), target)
    }
}

/// Swallows the trackpad's scroll events while a gesture captures.
final class ScrollCapture: @unchecked Sendable {
    static let shared = ScrollCapture()
    private struct State {
        var capturing = false
        var releasedAt = -TimeInterval.infinity
    }

    private let state = OSAllocatedUnfairLock(initialState: State())

    /// The trackpad's scroll runs about 10 ms behind its frames: after the
    /// last finger lifts it still sends the gesture's late began, ended and
    /// momentum (a fling, which navigated pages in T3), so the capture holds
    /// this long after the release.
    static let releaseTail: TimeInterval = 0.25
    private var tap: CFMachPort?
    private var source: CFRunLoopSource?
    /// A scroll the tap let through is running (began, not yet ended).
    private var scrolling = false
    /// Momentum after a captured gesture is dropped until a new scroll.
    private var dropMomentum = false

    /// Set from the frames; reads true until `releaseTail` after it was
    /// last set false.
    var capturing: Bool {
        get {
            let now = ProcessInfo.processInfo.systemUptime
            return state.withLock { $0.capturing || now - $0.releasedAt < Self.releaseTail }
        }
        set {
            let now = ProcessInfo.processInfo.systemUptime
            state.withLock {
                if $0.capturing, !newValue { $0.releasedAt = now }
                $0.capturing = newValue
            }
        }
    }

    var installed: Bool { tap != nil }

    /// kCGScrollPhase*: 1 began, 2 changed, 4 ended, 8 cancelled, 128 may begin.
    private static let phaseEnded: Int64 = 4

    /// Installs the tap on the main run loop; false without Accessibility.
    @MainActor
    func install() -> Bool {
        guard tap == nil else { return true }
        let mask = CGEventMask(1) << CGEventType.scrollWheel.rawValue
        guard let tap = CGEvent.tapCreate(
            tap: .cgSessionEventTap, place: .headInsertEventTap, options: .defaultTap,
            eventsOfInterest: mask,
            callback: { _, type, event, _ in ScrollCapture.shared.handle(type: type, event: event) },
            userInfo: nil)
        else { return false }
        let source = CFMachPortCreateRunLoopSource(nil, tap, 0)
        CFRunLoopAddSource(CFRunLoopGetMain(), source, .commonModes)
        CGEvent.tapEnable(tap: tap, enable: true)
        self.tap = tap
        self.source = source
        return true
    }

    /// Set from the tuning's `logEvents` (main thread, as the tap).
    var logEvents = false
    private let log = Logger(subsystem: "at.quickme.fleet.prism", category: "trackpad")

    private func handle(type: CGEventType, event: CGEvent) -> Unmanaged<CGEvent>? {
        guard logEvents else { return decide(type: type, event: event) }
        let before = (
            phase: event.getIntegerValueField(.scrollWheelEventScrollPhase),
            momentum: event.getIntegerValueField(.scrollWheelEventMomentumPhase),
            dx: event.getIntegerValueField(.scrollWheelEventPointDeltaAxis2),
            dy: event.getIntegerValueField(.scrollWheelEventPointDeltaAxis1))
        let kind = type == .scrollWheel ? "scroll" : "type \(type.rawValue)"
        let captured = capturing
        let result = decide(type: type, event: event)
        let outcome = result == nil ? "DROPPED" : event.getIntegerValueField(.scrollWheelEventScrollPhase) != before.phase ? "ENDED" : "passed"
        log.notice("event \(kind, privacy: .public) phase \(before.phase) momentum \(before.momentum) dx \(before.dx) dy \(before.dy) capturing \(captured) \(outcome, privacy: .public)")
        return result
    }

    private func decide(type: CGEventType, event: CGEvent) -> Unmanaged<CGEvent>? {
        if type == .tapDisabledByTimeout || type == .tapDisabledByUserInput {
            if let tap { CGEvent.tapEnable(tap: tap, enable: true) }
            return Unmanaged.passUnretained(event)
        }
        guard type == .scrollWheel, event.getIntegerValueField(.scrollWheelEventIsContinuous) != 0 else {
            return Unmanaged.passUnretained(event)
        }
        let phase = event.getIntegerValueField(.scrollWheelEventScrollPhase)
        let momentum = event.getIntegerValueField(.scrollWheelEventMomentumPhase)
        if capturing {
            dropMomentum = true
            if scrolling, phase != 0 {
                // End the scroll that ran when the fingers landed, so no view
                // waits for its end.
                scrolling = false
                for field: CGEventField in [
                    .scrollWheelEventDeltaAxis1, .scrollWheelEventDeltaAxis2,
                    .scrollWheelEventPointDeltaAxis1, .scrollWheelEventPointDeltaAxis2,
                    .scrollWheelEventFixedPtDeltaAxis1, .scrollWheelEventFixedPtDeltaAxis2,
                ] {
                    event.setIntegerValueField(field, value: 0)
                }
                event.setIntegerValueField(.scrollWheelEventScrollPhase, value: Self.phaseEnded)
                return Unmanaged.passUnretained(event)
            }
            return nil
        }
        if momentum != 0 {
            return dropMomentum ? nil : Unmanaged.passUnretained(event)
        }
        if phase == 1 || phase == 128 { dropMomentum = false }
        // The rest of a trackpad scroll the capture cut; continuous events
        // without a phase (smooth-scrolling mice, synthesized scrolls) pass.
        if dropMomentum, phase != 0, phase != 1, phase != 128 { return nil }
        switch phase {
        case 1, 2: scrolling = true
        case 4, 8: scrolling = false
        default: break
        }
        return Unmanaged.passUnretained(event)
    }
}

/// The gestures, running: owns the devices, the tap and the settings.
@MainActor
final class TrackpadGestures {
    nonisolated static let directory = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("Prism")
    nonisolated static let tuningFile = directory.appendingPathComponent("trackpad.json")
    nonisolated static let modelFile = directory.appendingPathComponent("trackpad-intent.json")

    private let haptics = TrackpadHaptics()
    private var tuning = GestureTuning()
    private var model = IntentModel.standard
    private var settingsStamp: [Date?] = []
    private var tapTimer: Timer?
    private var observers: [NSObjectProtocol] = []
    private var notifyPort: IONotificationPortRef?
    private var reopen: DispatchWorkItem?
    private let log = Logger(subsystem: "at.quickme.fleet.prism", category: "trackpad")

    func start() {
        guard Multitouch.available else {
            log.error("MultitouchSupport is unavailable; no trackpad gestures")
            return
        }
        loadSettings()
        let haptics = self.haptics
        TrackpadDevices.shared.onFrame = { _, entry, frame in
            guard let recognizer = entry.recognizer else { return }
            let fingersBefore = recognizer.fingerCount
            let phaseBefore = recognizer.phase
            let actions = recognizer.process(frame)
            if recognizer.tuning.logEvents, fingersBefore != recognizer.fingerCount || phaseBefore != recognizer.phase {
                let log = Logger(subsystem: "at.quickme.fleet.prism", category: "trackpad")
                log.notice("frame \(frame.t) fingertips \(recognizer.fingerCount) contacts \(frame.contacts.filter(\.touching).count) phase \(String(describing: recognizer.phase), privacy: .public)")
            }
            let capturing = TrackpadDevices.anyCapturing(besides: recognizer) || recognizer.blocksScroll
            ScrollCapture.shared.capturing = capturing
            guard !actions.isEmpty else { return }
            let deviceID = entry.deviceID
            let volumeStep = recognizer.tuning.volumeStep
            // A fast flick steps several times a frame: one volume change.
            let steps = actions.reduce(0) { $0 + ($1 == .volumeUp ? 1 : $1 == .volumeDown ? -1 : 0) }
            if steps != 0 { Self.stepVolume(steps, deviceID: deviceID, volumeStep: volumeStep, haptics: haptics) }
            for action in actions {
                switch action {
                case .skipTick: haptics.play(.crumble(progress: recognizer.skipProgress), deviceID: deviceID)
                case .skipCommit: haptics.play(.commit, deviceID: deviceID)
                case .skipUncommit: haptics.play(.uncommit, deviceID: deviceID)
                case .nextTrack, .previousTrack: Self.skip(action)
                case .playPause: TrackpadPlayback.toggleOrOpen()
                case .volumeUp, .volumeDown: break
                }
            }
        }
        open()
        installTap()
        let workspace = NSWorkspace.shared.notificationCenter
        observers.append(workspace.addObserver(forName: NSWorkspace.didWakeNotification, object: nil, queue: .main) { _ in
            MainActor.assumeIsolated { self.scheduleOpen(after: 1.5) }
        })
        watchDevices()
    }

    /// `steps` volume steps (negative: down) with their haptic: a tick, or
    /// a firm click at the volume's ends.
    nonisolated private static func stepVolume(_ steps: Int, deviceID: UInt64, volumeStep: Double, haptics: TrackpadHaptics) {
        if abs(volumeStep - 1.0 / 16) > 1e-6, let (old, volume) = MediaKeys.stepVolume(by: Double(steps) * volumeStep) {
            // The spring once as the volume arrives at an end; pushing on
            // past it is silent.
            let atEnd = volume <= 0 || volume >= 1
            let wasThere = abs(old - volume) < 0.001
            if !atEnd {
                haptics.play(.step(level: volume), deviceID: deviceID)
            } else if !wasThere {
                haptics.play(.end, deviceID: deviceID)
            }
            return
        }
        let output = MediaKeys.outputVolume()
        let atEnd = output.map { steps > 0 ? $0.volume >= 0.999 && !$0.muted : $0.volume <= 0.001 } ?? false
        if !atEnd {
            let level = output.map { Double($0.volume) + Double(steps) / 16 }
            haptics.play(.step(level: level), deviceID: deviceID)
        }
        DispatchQueue.main.async {
            for _ in 0..<abs(steps) { MediaKeys.press(steps > 0 ? .volumeUp : .volumeDown) }
        }
    }

    /// The skip, when the fingers lift (its click was the commit's).
    nonisolated private static func skip(_ action: GestureAction) {
        DispatchQueue.main.async {
            MediaKeys.press(action)
        }
    }

    private func open() {
        let tuning = self.tuning
        let model = self.model
        let count = TrackpadDevices.shared.open { GestureRecognizer(tuning: tuning, model: model) }
        // A trackpad gone mid-gesture never sends the frame that ends it.
        ScrollCapture.shared.capturing = false
        haptics.closeAll()
        log.info("trackpad gestures on \(count) trackpad(s), model \(model.source, privacy: .public)")
    }

    /// Changed settings go to the open trackpads' recognizers in place.
    private func applySettings() {
        loadSettings()
        let devices = TrackpadDevices.shared
        devices.lock.lock()
        for entry in devices.entries.values {
            entry.recognizer?.tuning = tuning
            entry.recognizer?.model = model
        }
        devices.lock.unlock()
        log.info("trackpad gestures: settings read again, model \(self.model.source, privacy: .public)")
    }

    private func scheduleOpen(after delay: TimeInterval) {
        reopen?.cancel()
        let work = DispatchWorkItem { [weak self] in
            MainActor.assumeIsolated {
                self?.loadSettings()
                self?.open()
            }
        }
        reopen = work
        DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: work)
    }

    /// The tap needs Accessibility: asks once, then tries again every few
    /// seconds until granted. Also reads changed settings then.
    private func installTap() {
        if ScrollCapture.shared.install() {
            log.info("trackpad gestures capture the scroll")
        } else {
            let options = [kAXTrustedCheckOptionPrompt.takeUnretainedValue() as String: true] as CFDictionary
            _ = AXIsProcessTrustedWithOptions(options)
            log.notice("trackpad gestures wait for Accessibility to capture the scroll")
        }
        tapTimer = Timer.scheduledTimer(withTimeInterval: 5, repeats: true) { _ in
            MainActor.assumeIsolated {
                if !ScrollCapture.shared.installed, ScrollCapture.shared.install() {
                    self.log.info("trackpad gestures capture the scroll")
                }
                if self.settingsChanged() { self.applySettings() }
            }
        }
    }

    /// A trackpad attached or detached (IOKit's AppleMultitouchDevice) opens
    /// the devices again.
    private func watchDevices() {
        guard let port = IONotificationPortCreate(kIOMainPortDefault) else { return }
        notifyPort = port
        CFRunLoopAddSource(CFRunLoopGetMain(), IONotificationPortGetRunLoopSource(port).takeUnretainedValue(), .defaultMode)
        let context = Unmanaged.passUnretained(self).toOpaque()
        let callback: IOServiceMatchingCallback = { context, iterator in
            while case let service = IOIteratorNext(iterator), service != 0 { IOObjectRelease(service) }
            guard let context else { return }
            let gestures = Unmanaged<TrackpadGestures>.fromOpaque(context).takeUnretainedValue()
            TrackpadDevices.shared.forget()
            MainActor.assumeIsolated { gestures.scheduleOpen(after: 1) }
        }
        for type in [kIOFirstMatchNotification, kIOTerminatedNotification] {
            var iterator: io_iterator_t = 0
            IOServiceAddMatchingNotification(port, type, IOServiceMatching("AppleMultitouchDevice"), callback, context, &iterator)
            // Arms the notification; the devices there now are already open.
            while case let service = IOIteratorNext(iterator), service != 0 { IOObjectRelease(service) }
        }
    }

    private func stamps() -> [Date?] {
        [Self.tuningFile, Self.modelFile].map {
            (try? FileManager.default.attributesOfItem(atPath: $0.path))?[.modificationDate] as? Date
        }
    }

    private func settingsChanged() -> Bool { stamps() != settingsStamp }

    private func loadSettings() {
        settingsStamp = stamps()
        tuning = (try? JSONDecoder().decode(GestureTuning.self, from: Data(contentsOf: Self.tuningFile))) ?? GestureTuning()
        ScrollCapture.shared.logEvents = tuning.logEvents
        if let trained = try? JSONDecoder().decode(IntentModel.self, from: Data(contentsOf: Self.modelFile)), trained.valid {
            model = trained
        } else {
            model = .standard
        }
    }
}

extension TrackpadDevices {
    /// Whether another trackpad's recognizer captures (the lock held).
    static func anyCapturing(besides recognizer: GestureRecognizer) -> Bool {
        shared.entries.values.contains { $0.recognizer !== recognizer && $0.recognizer?.blocksScroll == true }
    }
}

// MARK: - Tools: trackpad-status, -record, -replay, -train, -haptic

enum TrackpadTools {
    /// JSON lines: a header {"width", "height"} per device, then every frame
    /// with contacts (and the empty one after them) as a TouchFrame plus "d",
    /// the device's index.
    struct Line: Codable {
        var d: Int
        var t: Double?
        var contacts: [TouchContact]?
        var width: Double?
        var height: Double?
    }

    static func status() {
        print("MultitouchSupport: \(Multitouch.available ? "loaded" : "unavailable")")
        let count = TrackpadDevices.shared.open { nil }
        TrackpadDevices.shared.lock.lock()
        for entry in TrackpadDevices.shared.entries.values {
            print("trackpad \(entry.deviceID): \(entry.builtIn ? "built-in" : "external"), \(entry.width) × \(entry.height) mm")
        }
        TrackpadDevices.shared.lock.unlock()
        TrackpadDevices.shared.close()
        if count == 0 { print("no trackpads") }
        print("Accessibility (scroll capture, media keys): \(AXIsProcessTrusted() ? "granted" : "not granted")")
        let tuning = (try? JSONDecoder().decode(GestureTuning.self, from: Data(contentsOf: TrackpadGestures.tuningFile)))
        print("tuning: \(tuning == nil ? "defaults" : TrackpadGestures.tuningFile.path)")
        let model = (try? JSONDecoder().decode(IntentModel.self, from: Data(contentsOf: TrackpadGestures.modelFile))).flatMap { $0.valid ? $0 : nil }
        print("intent model: \(model?.source ?? IntentModel.standard.source)")
        if let output = MediaKeys.outputVolume() {
            print("output volume: \(Int((output.volume * 100).rounded()))%\(output.muted ? ", muted" : "")")
        }
    }

    /// Records every trackpad's frames to `path` for `seconds`, printing a
    /// line per touch and lift.
    static func record(path: String, seconds: Double) {
        guard FileManager.default.createFile(atPath: path, contents: nil),
              let file = FileHandle(forWritingAtPath: path) else { fail("cannot write \(path)") }
        let encoder = JSONEncoder()
        var index: [Multitouch.Device: Int] = [:]
        var lastCount: [Int: Int] = [:]
        let queue = DispatchQueue(label: "trackpad-record")
        TrackpadDevices.shared.onFrame = { device, entry, frame in
            let d = index[device] ?? {
                let d = index.count
                index[device] = d
                let header = Line(d: d, width: entry.width, height: entry.height)
                file.write((try! encoder.encode(header)) + Data("\n".utf8))
                return d
            }()
            let touching = frame.contacts.filter(\.touching).count
            guard !frame.contacts.isEmpty || lastCount[d, default: 0] > 0 else { return }
            if touching != lastCount[d, default: 0] {
                let sizes = frame.contacts.filter(\.touching).map { String(format: "%.0f×%.0f", $0.major, $0.minor) }
                queue.async { print(String(format: "%8.3f  %d finger(s)  %@", frame.t, touching, sizes.joined(separator: " "))) }
            }
            lastCount[d] = frame.contacts.isEmpty ? 0 : max(touching, 1)
            let line = Line(d: d, t: frame.t, contacts: frame.contacts)
            file.write((try! encoder.encode(line)) + Data("\n".utf8))
        }
        let count = TrackpadDevices.shared.open { nil }
        guard count > 0 else { fail("no trackpads") }
        print("recording \(count) trackpad(s) for \(Int(seconds)) s to \(path)")
        RunLoop.main.run(until: Date().addingTimeInterval(seconds))
        TrackpadDevices.shared.close()
        try? file.close()
        print("done")
    }

    static func load(_ path: String) -> [Int: [TouchFrame]] {
        guard let text = try? String(contentsOfFile: path, encoding: .utf8) else { fail("cannot read \(path)") }
        let decoder = JSONDecoder()
        var frames: [Int: [TouchFrame]] = [:]
        for line in text.split(separator: "\n") {
            guard let l = try? decoder.decode(Line.self, from: Data(line.utf8)), let t = l.t else { continue }
            frames[l.d, default: []].append(TouchFrame(t: t, contacts: l.contacts ?? []))
        }
        return frames
    }

    static func settings() -> (GestureTuning, IntentModel) {
        let tuning = (try? JSONDecoder().decode(GestureTuning.self, from: Data(contentsOf: TrackpadGestures.tuningFile))) ?? GestureTuning()
        let model = (try? JSONDecoder().decode(IntentModel.self, from: Data(contentsOf: TrackpadGestures.modelFile))).flatMap { $0.valid ? $0 : nil }
        return (tuning, model ?? .standard)
    }

    /// Runs the recognizer over recordings: every decision with its
    /// features, every action, and each touch episode's shape.
    static func replay(paths: [String]) {
        let (tuning, model) = settings()
        print("model: \(model.source); features: \(IntentModel.featureNames.joined(separator: ", "))")
        for path in paths {
            print("== \(path)")
            for (d, frames) in load(path).sorted(by: { $0.key < $1.key }) {
                let recognizer = GestureRecognizer(tuning: tuning, model: model)
                recognizer.onDecision = { decision in
                    let f = decision.features.map { String(format: "%.2f", $0) }.joined(separator: " ")
                    print(String(format: "%8.3f  [%d] decision p=%.3f %@  (%@)", decision.time, d, decision.probability,
                                 decision.accepted ? "accept" : "reject", f))
                }
                var maxFingers = 0
                var majors: [Double] = []
                var start: Double?
                for frame in frames {
                    let touching = frame.contacts.filter(\.touching)
                    if !touching.isEmpty, start == nil { start = frame.t }
                    maxFingers = max(maxFingers, touching.count)
                    majors += touching.map(\.major)
                    for action in recognizer.process(frame) {
                        print(String(format: "%8.3f  [%d] %@", frame.t, d, action.rawValue))
                    }
                    if touching.isEmpty, let s = start {
                        majors.sort()
                        let median = majors.isEmpty ? 0 : majors[majors.count / 2]
                        print(String(format: "%8.3f  [%d] touch episode %.2f s, up to %d contacts, ellipse major median %.1f max %.1f",
                                     s, d, frame.t - s, maxFingers, median, majors.last ?? 0))
                        start = nil
                        maxFingers = 0
                        majors = []
                    }
                }
            }
        }
    }

    /// Fits the intent model to recordings (file names starting "swipe" are
    /// deliberate swipes, the rest are not) and writes it for the app.
    static func train(paths: [String], write: Bool) {
        let (tuning, _) = settings()
        var samples: [IntentTraining.Sample] = []
        for path in paths {
            let label: Double = URL(fileURLWithPath: path).lastPathComponent.hasPrefix("swipe") ? 1 : 0
            for frames in load(path).values {
                samples += IntentTraining.samples(frames: frames, label: label, source: path, tuning: tuning)
            }
        }
        let positives = samples.filter { $0.label == 1 }.count
        guard positives > 0, positives < samples.count else {
            fail("need decisions from both swipe* and other recordings (have \(positives) swipes, \(samples.count - positives) others)")
        }
        // Leave-one-out: how often each sample is right when the model
        // never saw it.
        var heldOutCorrect = 0
        for i in samples.indices {
            var rest = samples
            let held = rest.remove(at: i)
            let model = IntentTraining.fit(rest, steps: 1500)
            if (model.probability(held.features) >= 0.5) == (held.label == 1) { heldOutCorrect += 1 }
        }
        let model = IntentTraining.fit(samples)
        let standardCorrect = samples.filter { (IntentModel.standard.probability($0.features) >= 0.5) == ($0.label == 1) }.count
        print("\(positives) swipes, \(samples.count - positives) other motions")
        print("hand-set model: \(standardCorrect)/\(samples.count) right")
        print("trained model: \(heldOutCorrect)/\(samples.count) right on held-out samples (leave-one-out)")
        for (name, (w, (m, s))) in zip(IntentModel.featureNames, zip(model.weights, zip(model.mean, model.scale))) {
            print(String(format: "  %-14@ weight %+6.2f  (mean %.2f, sd %.2f)", name as NSString, w, m, s))
        }
        print(String(format: "  bias %+.2f", model.bias))
        for s in samples where (model.probability(s.features) >= 0.5) != (s.label == 1) {
            print(String(format: "  wrong: %@ p=%.2f", s.source, model.probability(s.features)))
        }
        guard write else { return }
        try? FileManager.default.createDirectory(at: TrackpadGestures.directory, withIntermediateDirectories: true)
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        do {
            try encoder.encode(model).write(to: TrackpadGestures.modelFile)
            print("wrote \(TrackpadGestures.modelFile.path); the app reads it within 5 s")
        } catch {
            fail("cannot write the model: \(error.localizedDescription)")
        }
    }

    /// The default demo: waveform 6 (the tick) with its two float
    /// parameters varied, then the other waveforms.
    static let demo: [(Int32, Float, Float)] = [
        (6, 0, 2), (6, 0, 0.25), (6, 0, 1), (6, 0, 4), (6, 0, 8), (6, 1, 2), (6, 4, 2),
        (1, 0, 2), (2, 0, 2), (3, 0, 2), (4, 0, 2), (5, 0, 2), (15, 0, 2), (16, 0, 2),
    ]

    /// Plays actuator clicks (WAVEFORM[:A:B]) to pick the haptics, each
    /// numbered on standard output, with the trackpad open as in the app (the
    /// actuator plays only while a frame callback is registered).
    static func haptic(_ clicks: [(Int32, Float, Float)]) {
        let haptics = TrackpadHaptics()
        TrackpadDevices.shared.onFrame = { _, _, _ in }
        _ = TrackpadDevices.shared.open { nil }
        TrackpadDevices.shared.lock.lock()
        let ids = TrackpadDevices.shared.entries.values.filter(\.builtIn).map(\.deviceID)
            + TrackpadDevices.shared.entries.values.filter { !$0.builtIn }.map(\.deviceID)
        TrackpadDevices.shared.lock.unlock()
        guard let id = ids.first else { fail("no trackpads") }
        let wait = { (seconds: TimeInterval) in RunLoop.main.run(until: Date().addingTimeInterval(seconds)) }
        print("rest a finger on the trackpad")
        fflush(stdout)
        wait(4)
        for (index, (waveform, a, b)) in clicks.enumerated() {
            wait(0.4)
            let played = haptics.play(waveform: waveform, a: a, b: b, deviceID: id)
            print("click \(index + 1): waveform \(waveform) a \(a) b \(b): \(played ? "played" : "failed")")
            fflush(stdout)
            wait(1.4)
        }
        haptics.closeAll()
        TrackpadDevices.shared.close()
    }
}
