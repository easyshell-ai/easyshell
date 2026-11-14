package com.easyshell.server.ai.resource;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface ResourceAgentRepository extends JpaRepository<ResourceAgent, String> {
    Optional<ResourceAgent> findByResourceTypeAndResourceIdAndResourceGeneration(
            ResourceType resourceType, String resourceId, long resourceGeneration);
}
