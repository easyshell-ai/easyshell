package com.easyshell.server.ai.team.execution.contract;

import java.util.List;

/** Purpose-built model facts only: no authorization scope, actor address, credentials or private reasoning. */
public record FrozenBoundFacts(int schemaVersion, String captureId, String capturedAt,
        String capabilityDigest, String profile, String completeness,
        List<HostFact> hosts, Stats stats, ClusterFact cluster) {
    public FrozenBoundFacts { hosts = List.copyOf(hosts); }
    public record HostFact(String factId, String hostRef, long generation, String hostname, String ip,
            String os, String arch, Integer status, Double cpu, Double memory, Double disk) {}
    public record Stats(int total, long online, long offline, long unstable,
            Double averageCpu, Double averageMemory, Double averageDisk) {}
    public record Member(String hostRef, long generation) {}
    public record ClusterFact(String clusterRef, String name, String description, int hostCount, List<Member> members) {
        public ClusterFact { members = List.copyOf(members); }
    }
}
