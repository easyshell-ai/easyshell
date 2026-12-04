package com.easyshell.server.ai.extension.skill;

import java.net.URI;

@FunctionalInterface
interface SkillSourceReader {
    byte[] read(URI origin, URI target, String accept, int limit, long deadline);
}
