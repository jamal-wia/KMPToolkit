import ReplayKit
import SampleBroadcast

/// The broadcast upload extension of row I17: every audio buffer goes to the library's forwarder.
class SampleHandler: RPBroadcastSampleHandler {
    private var lab: LabBroadcast?

    override func broadcastStarted(withSetupInfo setupInfo: [String: NSObject]?) {
        // The extension also writes its own files; set either to false to forward without them.
        lab = LabBroadcast(appGroupIdentifier: "group.io.github.jamal-wia.kmptoolkit.sample", writeWav: true, writeFlac: true)
    }

    override func processSampleBuffer(_ sampleBuffer: CMSampleBuffer, with sampleBufferType: RPSampleBufferType) {
        lab?.forward(sampleBuffer: Unmanaged.passUnretained(sampleBuffer).toOpaque(), type: Int64(sampleBufferType.rawValue))
    }

    override func broadcastFinished() {
        lab?.finished()
        lab = nil
    }
}
