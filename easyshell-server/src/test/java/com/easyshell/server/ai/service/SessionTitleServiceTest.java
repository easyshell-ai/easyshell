package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("SessionTitleService — 标题清洗与主题提取")
class SessionTitleServiceTest {

    @Test
    void cleanTitleRejectsMarkdownAndConversationalReplies() {
        String hijacked = "好，这个操作属于**只读低风险**，我可以直接执行，不需要你点确认卡。先跟你确认一下范围，避免白跑：\n## 需要你定两件事";
        assertThat(SessionTitleService.cleanTitle(hijacked)).isNull();
        assertThat(SessionTitleService.cleanTitle("## 磁盘排查报告\n详情如下")).isNull();
        assertThat(SessionTitleService.cleanTitle("好的，我来帮你排查磁盘。首先检查挂载点。")).isNull();
        assertThat(SessionTitleService.cleanTitle("```bash\ndf -h\n```")).isNull();
    }

    @Test
    void cleanTitleAcceptsConcisePlainTitleAndStripsWrapperNoise() {
        assertThat(SessionTitleService.cleanTitle("“标题：两台主机磁盘占用排查”")).isEqualTo("两台主机磁盘占用排查");
        assertThat(SessionTitleService.cleanTitle("Title: Disk usage check.")).isEqualTo("Disk usage check.");
    }

    @Test
    void selectTopicUserMessageSkipsTrivialGreetingWhenSubstantiveFollowUpExists() {
        AiChatMessage m1 = new AiChatMessage();
        m1.setRole("user");
        m1.setContent("你是谁");
        AiChatMessage m2 = new AiChatMessage();
        m2.setRole("assistant");
        m2.setContent("我是 EasyShell 智能运维助手");
        AiChatMessage m3 = new AiChatMessage();
        m3.setRole("user");
        m3.setContent("看下磁盘占用");

        assertThat(SessionTitleService.selectTopicUserMessage(List.of(m1, m2, m3), "你是谁"))
                .isEqualTo("看下磁盘占用");
    }
}
