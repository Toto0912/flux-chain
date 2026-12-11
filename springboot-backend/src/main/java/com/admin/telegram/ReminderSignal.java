package com.admin.telegram;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.Semaphore;

@Component
public class ReminderSignal {
    final Semaphore plans = new Semaphore(0), events = new Semaphore(0);

    void afterCommit() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            wake();
            return;
        }
        for (var sync : TransactionSynchronizationManager.getSynchronizations())
            if (sync instanceof WakeAfterCommit) return;
        TransactionSynchronizationManager.registerSynchronization(new WakeAfterCommit());
    }

    private class WakeAfterCommit implements TransactionSynchronization {
        @Override
        public void afterCommit() {
            wake();
        }
    }

    private void wake() {
        if (plans.availablePermits() == 0) plans.release();
        if (events.availablePermits() == 0) events.release();
    }
}
