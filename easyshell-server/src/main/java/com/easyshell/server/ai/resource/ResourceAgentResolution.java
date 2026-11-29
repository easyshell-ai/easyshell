package com.easyshell.server.ai.resource;

import java.util.Optional;

/** Immutable public view. A missing scope must never be interpreted as global scope. */
public record ResourceAgentResolution(String id, ResourceType resourceType, String resourceId,
                                      long resourceGeneration, String displayName, String templateKey,
                                      ResourceQualification qualification, Optional<ResourceScope> scope) { }
