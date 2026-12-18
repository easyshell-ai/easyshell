package com.easyshell.server.ai.attachment;

import com.easyshell.server.ai.attachment.repository.AiChatAttachmentRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;

/** List original uploads only. A message reference never allocates another blob or transfers ownership. */
@Service
@RequiredArgsConstructor
public class AttachmentLibrary {
    private static final String ORIGINALS = """
            FROM ai_chat_attachment a
            WHERE a.uploader_user_id=? AND a.source_id IS NULL AND a.size_bytes>0
              AND LOWER(a.original_name) NOT LIKE '%.pem' AND LOWER(a.original_name) NOT LIKE '%.key'
              AND LOWER(a.original_name) NOT IN ('id_rsa','id_ed25519','id_ecdsa','id_dsa')
              AND LOCATE('PRIVATE KEY',a.extracted_text)=0
            """;
    // Earlier session deletions could leave both original and alias rows pointing at missing messages.
    private static final String LIVE_BINDINGS = """
            FROM ai_chat_attachment b JOIN ai_chat_message m ON m.id=b.message_id AND m.session_id=b.session_id
            WHERE
            """;
    private final JdbcTemplate jdbc;
    private final AiChatAttachmentRepository attachments;
    private final AttachmentStorage storage;
    private final LiteUserAccess users;
    private final SensitiveDataFilter filter;

    public record Item(String id, String name, String mediaType, long sizeBytes, LocalDateTime createdAt,
                       boolean inUse, String parseStatus, String extractionCoverage, Integer textPages,
                       Integer totalPages) {}
    public record Page(List<Item> items, long total, long totalBytes, long matches) {}

    @Transactional(readOnly = true)
    public Page list(long actor, String query, int page, int limit) {
        users.requireActive(actor);
        if (page < 0 || page > 100_000 || limit < 1 || limit > 50 || query.length() > 255) {
            throw new BusinessException(400, "Invalid attachment search");
        }
        String term = query.strip().toLowerCase(Locale.ROOT);
        String matching = "LOCATE(?,LOWER(a.original_name))>0";
        var counts = jdbc.queryForObject("SELECT COUNT(*), COALESCE(SUM(a.size_bytes),0), COUNT(CASE WHEN "
                        + matching + " THEN 1 END) " + ORIGINALS,
                (rs, n) -> new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3)}, term, actor);
        var items = jdbc.query("SELECT a.id, a.original_name, a.media_type, a.size_bytes, a.created_at, "
                        + "(EXISTS (SELECT 1 " + LIVE_BINDINGS + "b.id=a.id) OR EXISTS (SELECT 1 "
                        + LIVE_BINDINGS + "b.source_id=a.id)), a.parse_status, a.text_pages, a.total_pages, "
                        + "CHAR_LENGTH(a.extracted_text)>0 " + ORIGINALS + " AND " + matching
                        + " ORDER BY a.created_at DESC, a.id DESC LIMIT ? OFFSET ?",
                (rs, n) -> {
                    String type = rs.getString(3);
                    var extraction = AttachmentExtraction.stored(type, rs.getString(7),
                            rs.getObject(8, Integer.class), rs.getObject(9, Integer.class));
                    if (extraction.hasText() && !rs.getBoolean(10)) extraction = AttachmentExtraction.UNKNOWN;
                    return new Item(rs.getString(1), filter.filter(rs.getString(2)), type,
                            rs.getLong(4), rs.getObject(5, LocalDateTime.class), rs.getBoolean(6),
                            extraction.status().name(), extraction.coverage().name(),
                            extraction.textPages(), extraction.totalPages());
                }, actor, term, limit, page * limit);
        return new Page(items, counts[0], counts[1], counts[2]);
    }

    @Transactional
    public void deleteUnused(long actor, String id) {
        users.requireActive(actor);
        AttachmentStorage.requireId(id);
        var source = attachments.findForUpdate(id).filter(row -> AttachmentService.isLibraryOriginal(row, actor))
                .orElseThrow(() -> new BusinessException(404, "Attachment not found"));
        // A reuse can commit while this request is waiting for the original's row lock.
        // Use a current read even under MySQL's default repeatable-read isolation.
        if (!jdbc.queryForList("SELECT b.id " + LIVE_BINDINGS + "b.id=? FOR UPDATE", String.class, id).isEmpty()
                || !jdbc.queryForList("SELECT b.id " + LIVE_BINDINGS + "b.source_id=? LIMIT 1 FOR UPDATE",
                        String.class, id).isEmpty()) {
            throw new BusinessException(409, "Attachment is in use");
        }
        jdbc.update("DELETE FROM ai_chat_attachment WHERE source_id=?", id);
        attachments.delete(source);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                try {
                    storage.delete(id);
                } catch (IOException failed) {
                    throw new BusinessException(500, "Unable to remove attachment file");
                }
            }
        });
    }
}
