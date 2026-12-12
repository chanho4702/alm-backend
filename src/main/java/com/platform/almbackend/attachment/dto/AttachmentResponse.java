package com.platform.almbackend.attachment.dto;

import com.platform.almbackend.domain.IssueAttachment;

import java.time.Instant;

public record AttachmentResponse(
        long id,
        long issueId,
        String filename,
        String contentType,
        long sizeBytes,
        long uploadedBy,
        Instant createdAt,
        /** 외부에서 가져온 첨부의 원래 올린 사람(V48) — 있으면 uploadedBy는 0 */
        String importedUploaderName
) {
    public static AttachmentResponse from(IssueAttachment a) {
        return new AttachmentResponse(a.getId(), a.getIssueId(), a.getFilename(), a.getContentType(),
                a.getSizeBytes(), a.getUploadedBy(), a.getCreatedAt(), a.getImportedUploaderName());
    }
}
