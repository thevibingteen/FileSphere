package com.filesphere.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Processes security behaviour signals synchronously AFTER the originating file
 * transaction commits, guaranteeing rolled-back operations are ignored while
 * isolating detection errors from normal file management flows.
 */
@Component
public class RansomwareDetectionListener {

    private static final Logger log = LoggerFactory.getLogger(RansomwareDetectionListener.class);

    private final RansomwareDetectionService ransomwareDetectionService;

    public RansomwareDetectionListener(RansomwareDetectionService ransomwareDetectionService) {
        this.ransomwareDetectionService = ransomwareDetectionService;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onSecurityBehaviorSignal(SecurityBehaviorSignal signal) {
        if (signal == null || signal.backgroundJob()) {
            return;
        }
        try {
            ransomwareDetectionService.processCommittedSignal(signal);
        } catch (RuntimeException ex) {
            log.error("Ransomware detection evaluation failed safely without impacting file operation (eventKey={}, actor={})",
                    signal.eventKey(), signal.actorUserId(), ex);
        }
    }
}
