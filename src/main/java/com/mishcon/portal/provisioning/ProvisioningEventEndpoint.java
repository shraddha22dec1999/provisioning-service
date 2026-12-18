package com.mishcon.portal.provisioning;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.mishcon.portal.common.events.Topics;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Without Kafka (the free Render demo) the request service POSTs the provisioning hand-over here
 * instead of publishing it on portal.provisioning.requested. Only there when Kafka is off; on
 * Render the service-token filter keeps it to callers with the internal token.
 */
@RestController
@ConditionalOnProperty(name = "portal.kafka.enabled", havingValue = "false")
class ProvisioningEventEndpoint {
    private final ProvisioningEventListener listener;

    ProvisioningEventEndpoint(ProvisioningEventListener listener) {
        this.listener = listener;
    }

    @PostMapping("/internal/events/" + Topics.PROVISIONING_REQUESTED)
    @ResponseStatus(HttpStatus.ACCEPTED)
    void on(@RequestBody String payload) throws JsonProcessingException {
        listener.on(payload);
    }
}
