package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.HostSoftwareInventory;
import com.easyshell.server.ai.repository.HostSoftwareInventoryRepository;
import com.easyshell.server.common.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** Read-only compatibility for historical inventory and retired detection tasks. */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class HostIntelligenceService {
    private final HostSoftwareInventoryRepository inventoryRepository;
    private final DetectionResultAccess detectionAccess;

    public void validateLegacyTask(String taskId, String agentId, Long actor) {
        int status = detectionAccess.requireJobStatus(actor, taskId, agentId);
        if (status == 0 || status == 1) throw BusinessException.coded(202, "INVENTORY_TASK_PENDING");
        if (status != 2) throw BusinessException.coded(400, "INVENTORY_TASK_FAILED");
    }

    public List<HostSoftwareInventory> getSoftwareList(String agentId) {
        return inventoryRepository.findByAgentIdAndIsDockerContainerFalseOrderByDetectedAtDesc(agentId);
    }

    public List<HostSoftwareInventory> getDockerContainers(String agentId) {
        return inventoryRepository.findByAgentIdAndIsDockerContainerTrueOrderByDetectedAtDesc(agentId);
    }

    public List<HostSoftwareInventory> getAllInventory(String agentId) {
        return inventoryRepository.findByAgentIdOrderByDetectedAtDesc(agentId);
    }
}
