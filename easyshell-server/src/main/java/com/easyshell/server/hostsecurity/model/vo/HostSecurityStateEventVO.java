package com.easyshell.server.hostsecurity.model.vo;

import com.easyshell.server.hostsecurity.entity.HostSecurityStateEvent;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityObservationSource;

import java.time.LocalDateTime;

public record HostSecurityStateEventVO(
        Long id,
        HostSecurityDisposition fromDisposition,
        HostSecurityDisposition toDisposition,
        Long actorUserId,
        HostSecurityObservationSource source,
        String reason,
        Long expectedVersion,
        LocalDateTime createdAt) {

    public static HostSecurityStateEventVO from(HostSecurityStateEvent event) {
        return new HostSecurityStateEventVO(event.getId(), event.getFromDisposition(),
                event.getToDisposition(), event.getActorUserId(), event.getSource(),
                event.getReason(), event.getExpectedVersion(), event.getCreatedAt());
    }
}
