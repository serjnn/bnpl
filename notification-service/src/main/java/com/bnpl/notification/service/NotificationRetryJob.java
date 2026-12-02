package com.bnpl.notification.service;

import com.bnpl.notification.config.NotificationProperties;
import com.bnpl.notification.domain.NotificationEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class NotificationRetryJob {

    private static final Logger log = LoggerFactory.getLogger(NotificationRetryJob.class);

    private final NotificationTransactionService transactionService;
    private final NotificationService notificationService;
    private final NotificationProperties properties;

    public NotificationRetryJob(NotificationTransactionService transactionService,
                                NotificationService notificationService,
                                NotificationProperties properties) {
        this.transactionService = transactionService;
        this.notificationService = notificationService;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${bnpl.notification.retry-poll-ms:30000}")
    public int retryPendingAndFailedNotifications() {
        int processed = 0;
        int batchSize = properties.retryBatchSize();
        while (true) {
            List<NotificationEntity> claimed = transactionService.claimDueForRetry(batchSize);
            if (claimed.isEmpty()) {
                break;
            }
            for (NotificationEntity item : claimed) {
                notificationService.dispatchAndUpdateStatus(item);
                processed++;
            }
        }
        if (processed > 0) {
            log.info("Notification retry job processed {} due notifications", processed);
        }
        return processed;
    }
}
