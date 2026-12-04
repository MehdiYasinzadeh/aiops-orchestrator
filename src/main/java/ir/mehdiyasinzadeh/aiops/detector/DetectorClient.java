package ir.mehdiyasinzadeh.aiops.detector;

import java.util.List;

/** Layer-1 anomaly gatekeeper: decides whether a window of log lines is NORMAL or an ERROR. */
public interface DetectorClient {

    /** Never throws: implementations degrade to a local rule filter when the detector is unavailable. */
    DetectionResult classify(String windowId, String serviceName, List<String> lines, long startLine, long endLine);
}
