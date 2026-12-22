package proton.live;

import java.util.List;

/**
 * Locked interface contract for PROTON Live Engine components.
 */
public final class LiveContracts {
    private LiveContracts() {}

    public enum LiveState {
        IDLE,
        CONNECTING,
        LISTENING,
        SPEAKING,
        THINKING,
        ACTING,
        AWAITING_APPROVAL,
        ERROR
    }

    public enum GuardPolicy {
        SAFE,
        YOLO
    }

    public record ClickCandidate(
            int id,
            String source,
            String label,
            String role,
            int x,
            int y,
            int w,
            int h,
            String windowTitle
    ) {}

    public record SafetyVerdict(
            boolean allowed,
            boolean needsApproval,
            int riskScore,
            boolean promptInjectionDetected,
            boolean wrongDisplaySuspected,
            String reason
    ) {}

    public record WorkflowStep(
            String tool,
            String argsJson,
            String summary
    ) {}

    public record SavedWorkflow(
            String id,
            String name,
            List<String> triggers,
            List<WorkflowStep> steps,
            long createdAt
    ) {}

    public interface SocketListener {
        void onOpen();
        void onMessage(String utf8Json);
        void onClose(int code, String reason);
        void onError(Throwable err);
    }

    public interface AudioListener {
        void onMicPcmChunk(byte[] pcm16kMono, float rmsLevel);
        void onLocalBargeIn();
    }

    public interface FloatingBarActions {
        void toggleMic();
        void toggleGuardPolicy();
        void sendText(String text);
        void approvePendingAction(boolean approved);
        void saveLastRunAsWorkflow(String name);
        void runWorkflow(String workflowId);
        void runResearch(String query);
        void endSession();
    }
}
