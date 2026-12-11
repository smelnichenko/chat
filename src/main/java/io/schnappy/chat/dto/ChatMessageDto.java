package io.schnappy.chat.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChatMessageDto {

    private String messageId;
    private long channelId;
    private UUID userUuid;
    private String username;
    private String content;
    private String parentMessageId;
    // text as the REST API writes it: Kafka's JSON mapper writes a time as seconds since 1970 unless told (the live pages
    // read this off Centrifugo)
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private Instant createdAt;
    private String hash;
    private String prevHash;
    private String editedContent;
    private Integer keyVersion;
    private String messageType;
    private String metadata;
}
