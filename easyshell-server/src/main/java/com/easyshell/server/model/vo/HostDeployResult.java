package com.easyshell.server.model.vo;

/** A batch never hides earlier accepted attempts behind a later rejected target. */
public record HostDeployResult(Long credentialId,boolean accepted,String attemptId,String code,HostCredentialVO target) {}
