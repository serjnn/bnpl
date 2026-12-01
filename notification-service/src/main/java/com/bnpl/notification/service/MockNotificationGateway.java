package com.bnpl.notification.service;

import com.bnpl.notification.config.NotificationProperties;
import com.bnpl.notification.domain.NotificationChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public class MockNotificationGateway {

    private static final Logger log = LoggerFactory.getLogger(MockNotificationGateway.class);

    private final NotificationProperties properties;

    public MockNotificationGateway(NotificationProperties properties) {
        this.properties = properties;
    }

    /**
     * Dispatches a mocked SMS or Push notification. Must execute strictly outside @Transactional.
     */
    public boolean dispatch(UUID userId, NotificationChannel channel, String template) {
        String provider = channel == NotificationChannel.SMS
                ? properties.smsProviderName()
                : properties.pushProviderName();
        log.info("[{}] Dispatched {} notification to userId={} using template={}",
                provider, channel, userId, template);
        return true;
    }
}
