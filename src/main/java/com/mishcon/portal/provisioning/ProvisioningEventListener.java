package com.mishcon.portal.provisioning;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mishcon.portal.common.events.ProvisioningRequested;
import com.mishcon.portal.common.events.Topics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Grants access when the request service says the last approval is in. Events are keyed by
 * requestId, so one request's events are handled in order. The outcome goes back on
 * portal.provisioning.completed.
 */
@Component
class ProvisioningEventListener {
    private static final Logger log = LoggerFactory.getLogger(ProvisioningEventListener.class);

    private final ProvisioningService service;
    private final ObjectMapper json;

    ProvisioningEventListener(ProvisioningService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    @KafkaListener(topics = Topics.PROVISIONING_REQUESTED)
    void on(String payload) throws JsonProcessingException {
        ProvisioningRequested e = json.readValue(payload, ProvisioningRequested.class);
        if (e.requestId() == null || e.requestId().isBlank()) {
            log.warn("Dropping provisioning event {} without a requestId", e.eventId());
            return;
        }
        service.onRequested(e);
    }
}
