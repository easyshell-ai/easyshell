package com.easyshell.server.repository;

/** A cluster or tag membership, without loading the Agent or its runtime data. */
public record TargetMember(Long parentId, String agentId) {}
