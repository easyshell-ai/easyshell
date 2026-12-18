package com.easyshell.server.ai.model.vo;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** One page of chat history ordered oldest to newest inside the page. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AiChatMessagePageVO {
    private List<AiChatMessageVO> items;
    private long revision;
    private Long appendBaseRevision;
    private boolean hasMore;
    /** Oldest returned message ID, or null when no older page exists. */
    private Long nextBeforeId;
}
