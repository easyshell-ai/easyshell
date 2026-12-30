package com.easyshell.server.ai.ops;

/** Recheck pending configuration questions only after the plan transaction commits. */
public record OpsConfigurationChanged(long planId) {}
