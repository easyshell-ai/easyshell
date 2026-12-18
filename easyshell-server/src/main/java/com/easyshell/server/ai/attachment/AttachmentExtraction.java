package com.easyshell.server.ai.attachment;

import com.easyshell.server.ai.attachment.entity.AiChatAttachment;

/** Coverage describes extraction before filtering and before preview or message budgets are applied. */
record AttachmentExtraction(Status status, Coverage coverage, Integer textPages, Integer totalPages) {
    enum Status { TEXT_EXTRACTED, NO_TEXT, IMAGE_READY, SIZE_LIMIT, TIMEOUT, UNAVAILABLE }
    enum Coverage { COMPLETE, PAGE_LIMIT, CHAR_LIMIT, NONE, UNKNOWN }

    static final AttachmentExtraction UNKNOWN = new AttachmentExtraction(Status.UNAVAILABLE, Coverage.UNKNOWN, null, null);
    static final AttachmentExtraction IMAGE = new AttachmentExtraction(Status.IMAGE_READY, Coverage.NONE, null, null);
    static final AttachmentExtraction SIZE_LIMIT = new AttachmentExtraction(Status.SIZE_LIMIT, Coverage.NONE, null, null);
    static final AttachmentExtraction TIMEOUT = new AttachmentExtraction(Status.TIMEOUT, Coverage.NONE, null, null);

    static AttachmentExtraction plain(String text) {
        return new AttachmentExtraction(text.isBlank() ? Status.NO_TEXT : Status.TEXT_EXTRACTED,
                Coverage.COMPLETE, null, null);
    }

    static AttachmentExtraction pdf(AttachmentParseProcess.Text result) {
        if (result.status() != AttachmentParseProcess.Status.OK || result.text() == null) return UNKNOWN;
        return pdf(result.text().isBlank() ? Status.NO_TEXT : Status.TEXT_EXTRACTED,
                result.textPages(), result.totalPages(), result.charLimited());
    }

    private static AttachmentExtraction pdf(Status status, Integer pages, Integer total, boolean charLimited) {
        if (pages == null || total == null || pages < 0 || pages > total
                || pages == 0 && (total != 0 || status == Status.TEXT_EXTRACTED || charLimited)) return UNKNOWN;
        var coverage = charLimited ? Coverage.CHAR_LIMIT : pages < total ? Coverage.PAGE_LIMIT : Coverage.COMPLETE;
        return new AttachmentExtraction(status, coverage, pages, total);
    }

    static AttachmentExtraction stored(AiChatAttachment file) {
        var evidence = stored(file.getMediaType(), file.getParseStatus(), file.getTextPages(), file.getTotalPages());
        if (file.getSizeBytes() <= 0 || evidence.hasText() && (file.getExtractedText() == null
                || file.getExtractedText().isBlank())) return UNKNOWN;
        return evidence;
    }

    /** A null or unrecognized receipt proves nothing, even when the legacy text column is populated. */
    static AttachmentExtraction stored(String type, String code, Integer pages, Integer total) {
        if (code == null || type == null) return UNKNOWN;
        boolean noCounts = pages == null && total == null;
        if (AttachmentService.IMAGE_MEDIA_TYPES.contains(type)) {
            if (noCounts && "SIZE_LIMIT".equals(code)) return SIZE_LIMIT;
            return noCounts && "IMAGE_READY".equals(code) ? IMAGE : UNKNOWN;
        }
        boolean pdf = "application/pdf".equals(type);
        if (!pdf && (!AttachmentService.TEXT_MEDIA_TYPES.contains(type) || !noCounts)) return UNKNOWN;
        return switch (code) {
            case "SIZE_LIMIT" -> noCounts ? SIZE_LIMIT : UNKNOWN;
            case "TIMEOUT" -> pdf && noCounts ? TIMEOUT : UNKNOWN;
            case "TEXT_EXTRACTED", "NO_TEXT" -> pdf ? pdf(Status.valueOf(code), pages, total, false)
                    : new AttachmentExtraction(Status.valueOf(code), Coverage.COMPLETE, null, null);
            case "TEXT_CHAR_LIMIT" -> pdf ? pdf(Status.TEXT_EXTRACTED, pages, total, true) : UNKNOWN;
            case "NO_TEXT_CHAR_LIMIT" -> pdf ? pdf(Status.NO_TEXT, pages, total, true) : UNKNOWN;
            default -> UNKNOWN;
        };
    }

    boolean hasText() {
        return status == Status.TEXT_EXTRACTED;
    }

    void store(AiChatAttachment file, String filteredText) {
        // The last page can be clipped even when every page was processed.
        String code = coverage == Coverage.CHAR_LIMIT ? (hasText() ? "TEXT_CHAR_LIMIT" : "NO_TEXT_CHAR_LIMIT")
                : status.name();
        file.setParseStatus(code);
        file.setTextPages(textPages);
        file.setTotalPages(totalPages);
        file.setExtractedText(hasText() ? filteredText : "");
    }
}
