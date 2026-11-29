package tbh.chat_app.controller;

import java.io.IOException;
import java.security.Principal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.messaging.handler.annotation.DestinationVariable;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import com.google.cloud.Timestamp;

import tbh.chat_app.dto.message.MessageEditDto;
import tbh.chat_app.dto.message.MessageReadReceiptRequest;
import tbh.chat_app.dto.message.MessageRequest;
import tbh.chat_app.dto.message.VoiceMessageDto;
import tbh.chat_app.config.jwt.UserPrincipal;
import tbh.chat_app.model.Chat;
import tbh.chat_app.model.Message;
import tbh.chat_app.service.ChatService;
import tbh.chat_app.service.MessageService;
import tbh.chat_app.service.S3Service;
import tbh.chat_app.service.UserService;


@RestController
@RequestMapping("/api/messages")
public class MessageController {

    private static final int MAX_READ_RECEIPT_MESSAGE_IDS = 100;

    @Autowired
    private SimpMessagingTemplate messagingTemplate;

    @Autowired
    private ChatService chatService;

    @Autowired
    private MessageService messageService;

    @Autowired
    private UserService userService;

    @Autowired
    private S3Service s3Service;

    @MessageMapping("/chat/{chatId}/read")
    public void markMessagesAsRead(
            @DestinationVariable String chatId,
            @Payload MessageReadReceiptRequest request,
            Principal connectedPrincipal) {
        if (!(connectedPrincipal instanceof Authentication authentication)
                || !(authentication.getPrincipal() instanceof UserPrincipal principal)) {
            throw new AccessDeniedException("An authenticated user is required");
        }
        if (request == null || request.messageIds() == null
                || request.messageIds().size() > MAX_READ_RECEIPT_MESSAGE_IDS) {
            throw new IllegalArgumentException("Invalid message read receipt");
        }

        Chat chat = chatService.getChat(chatId).block();
        if (chat == null) {
            throw new IllegalArgumentException("Chat not found");
        }
        String readerId = principal.getId();
        if (chat.getParticipants() == null || !chat.getParticipants().contains(readerId)) {
            throw new AccessDeniedException("User is not a participant in this chat");
        }

        Set<String> requestedIds = new LinkedHashSet<>(request.messageIds());
        List<String> acceptedIds = new ArrayList<>();
        int newlyReadCount = 0;
        for (String messageId : requestedIds) {
            if (messageId == null || messageId.isBlank()) {
                continue;
            }
            Message message = messageService.findById(messageId);
            if (message == null || !chatId.equals(message.getChatId())
                    || readerId.equals(message.getSenderId())) {
                continue;
            }

            List<String> readBy = message.getReadBy() == null
                    ? new ArrayList<>()
                    : new ArrayList<>(message.getReadBy());
            if (!readBy.contains(readerId)) {
                readBy.add(readerId);
                message.setReadBy(readBy);
                messageService.saveMessage(message);
                newlyReadCount++;
            }
            acceptedIds.add(messageId);
        }

        if (acceptedIds.isEmpty()) {
            return;
        }
        if (newlyReadCount > 0) {
            Map<String, Integer> unreadCounts = chat.getUnreadCounts();
            if (unreadCounts == null) {
                unreadCounts = new HashMap<>();
                chat.setUnreadCounts(unreadCounts);
            }
            Integer unreadCount = unreadCounts.get(readerId);
            if (unreadCount != null) {
                unreadCounts.put(readerId, Math.max(0, unreadCount - newlyReadCount));
                chatService.updateChat(chat);
            }
        }

        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "MESSAGE_READ");
        payload.put("chatId", chatId);
        payload.put("readerId", readerId);
        payload.put("messageIds", acceptedIds);

        messagingTemplate.convertAndSend(
            "/topic/chat/" + chatId,
            payload
        );
    }

    @PostMapping ("change/{chatId}/{newId}")
    public List<Message> changeChat(@PathVariable String chatId, @PathVariable String newId) {
       return messageService.changeChat(chatId, newId).collectList().block();
    }


    @MessageMapping("/chat/{chatId}/send")
    public Message sendMessage(@DestinationVariable String chatId, @Payload MessageRequest messageRequest) {
        // Check if chat exists in db
        Chat chat = chatService.getChat(chatId).block();
        if (chat == null) {
            throw new IllegalArgumentException("Chat not found");
        }

        Message message = new Message();
        message.setChatId(chatId);
        message.setSenderId(messageRequest.senderId());
        // message.setRecipientIds(messageRequest.recipientIds());
        message.setContent(messageRequest.content());

        if(messageRequest.attachmentUrl() != null) {
            // System.out.println("Attachment url: "+messageRequest.attachmentUrl());
            message.setAttachment(messageRequest.attachmentUrl());
            message.setAttachmentName(messageRequest.attachmentName());
        }

        if(messageRequest.replyToMessageId() != null) {
            message.setReplyToMessageId(messageRequest.replyToMessageId());
        }

        message.setSentAt(Timestamp.now());
        message.setReadBy(List.of());

        Message savedMessage = messageService.saveMessage(message);

        messagingTemplate.convertAndSend("/topic/chat/" + chatId, savedMessage);
        
        if(savedMessage.getContent() != "") {
            chat.setLastMessage(savedMessage.getContent());
        } else {
            chat.setLastMessage(savedMessage.getAttachmentName());
        }
        chat.setLastMessageTime(savedMessage.getSentAt());
        List<String> otherParticipants = chat.getParticipants()
            .stream()
            .filter(participant -> !participant.equals(savedMessage.getSenderId()))
            .toList();

        otherParticipants.forEach(participant -> {
            Integer unreadCount = chat.getUnreadCounts().get(participant);
            if (unreadCount == null) {
                chat.getUnreadCounts().put(participant, 1);
            } else {
                chat.getUnreadCounts().put(participant, unreadCount + 1);
            }
        });
        
        chatService.updateChat(chat);

        return savedMessage;

    }

    @GetMapping("/{messageId}")
    public ResponseEntity<?> getMessageById(@PathVariable String messageId) {
        return ResponseEntity.ok().body(messageService.findById(messageId));
    }

    @PutMapping("/{messageId}")
    public ResponseEntity<?> editMessage(@PathVariable String messageId, @RequestBody MessageEditDto messageEditDto) {
        Message message = messageService.findById(messageId);
        if (message == null) {
            return ResponseEntity.notFound().build();
        }

        if (messageEditDto.content() != null) message.setContent(messageEditDto.content());
        if (messageEditDto.attachmentUrl() != null) message.setAttachment(messageEditDto.attachmentUrl());
        if (messageEditDto.attachmentName() != null) message.setAttachmentName(messageEditDto.attachmentName());
        message.setEditedAt(Timestamp.now());


        Message updatedMessage = messageService.saveMessage(message);
        String chatId = updatedMessage.getChatId();

        Message latestMessage = updateLatestMessageForChat(chatId);

        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "MESSAGE_EDITED");
        payload.put("editedMessage", updatedMessage);
        payload.put("latestMessage", latestMessage);
        
        messagingTemplate.convertAndSend("/topic/chat/" + chatId, payload);

        return ResponseEntity.ok(updatedMessage);

    }

    // @GetMapping("{chatId}/latest")
    // public Message getLatestMessage(@PathVariable String chatId) {
    //     return messageCustomRepo.findLatestMessage(chatId);
    // }


    @DeleteMapping("/{messageId}")
    public ResponseEntity<?> deleteMessage(@PathVariable String messageId) {
        Message messageToBeDeleted = messageService.findById(messageId);
        if (messageToBeDeleted == null) {
            return ResponseEntity.notFound().build();
        }

        messageService.deleteMessage(messageId);
        if (messageToBeDeleted.getAttachment() != null) {
            s3Service.deleteFile(messageToBeDeleted.getAttachment());
        }

        String chatId = messageToBeDeleted.getChatId();
        Message latestMessage = updateLatestMessageForChat(chatId);
        if(latestMessage == null) {
            latestMessage = new Message();
            latestMessage.setContent(null);
            latestMessage.setSentAt(null);
        }

        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "MESSAGE_DELETED");
        payload.put("deletedMessage", messageToBeDeleted);
        payload.put("latestMessage", latestMessage);
        
        messagingTemplate.convertAndSend("/topic/chat/" + chatId, payload);
        
        return ResponseEntity.ok("Message deleted successfully.");
    }

    @GetMapping("/chat/{chatId}")
    public List<Message> fetchMessages(
        @PathVariable String chatId, 
        @RequestParam(required = false) String lastMsgId, 
        @RequestParam(defaultValue = "20") int size) {

        return messageService.fetchMessages(chatId, lastMsgId, size);
    }

    @PostMapping("/chat/{chatId}/upload-attachment")
    public ResponseEntity<String> uploadAttachment(
            @PathVariable String chatId,
            @RequestPart MultipartFile attachment,
            @AuthenticationPrincipal UserPrincipal principal) throws IOException {
        Chat chat = chatService.getChat(chatId).block();
        if (chat == null) return ResponseEntity.notFound().build();
        if (principal == null || chat.getParticipants() == null
                || !chat.getParticipants().contains(principal.getId())) {
            return ResponseEntity.status(403).build();
        }
        return ResponseEntity.ok(s3Service.uploadFile(attachment));
    }

    @PostMapping("/chat/{chatId}/upload-voice-message")
    public ResponseEntity<?> uploadVoiceMessage(@PathVariable String chatId, @ModelAttribute VoiceMessageDto voiceMessageDto) {
        try{
            String voice_url =s3Service.uploadFile(voiceMessageDto.voiceMessage());

            Message audioMessage = new Message();
            audioMessage.setChatId(chatId);
            audioMessage.setSenderId(voiceMessageDto.senderId());
            audioMessage.setAttachment(voice_url);
            // audioMessage.setAttachmentName(voiceMessageDto.voiceMessage().getOriginalFilename());
            if (voiceMessageDto.replyToMessageId() != null) {
                audioMessage.setReplyToMessageId(voiceMessageDto.replyToMessageId());
            }
            audioMessage.setSentAt(Timestamp.now());
            audioMessage.setReadBy(List.of());  

            Message savedMessage = messageService.saveMessage(audioMessage);

            messagingTemplate.convertAndSend("/topic/chat/" + chatId, savedMessage);
            return ResponseEntity.ok(savedMessage);
        } catch (Exception e) {
            throw new RuntimeException("Failed to upload voice message", e);
        }
    }

    @PutMapping("/{chatId}/read")
    public ResponseEntity<?> markMessageAsRead(@PathVariable String chatId, @RequestBody Map<String, String> requestBody) {
        Chat chat = chatService.getChat(chatId).block();
        if (chat == null) {
            return ResponseEntity.notFound().build();
        }

        String readerId = requestBody.get("readerId");
        if (readerId == null || readerId.isBlank()) {
            return ResponseEntity.badRequest().body("Missing readerId in request");
        }

        try {
            List<Message> unreadMessages = messageService.getUnreadMessagesInChatByReaderId(chatId, readerId);
            if (unreadMessages != null) {
                unreadMessages.forEach(msg -> {
                    msg.getReadBy().add(readerId);
                    messageService.saveMessage(msg);
                });
                chat.getUnreadCounts().put(String.valueOf(readerId), 0);
                chatService.updateChat(chat);
            }
        } catch(Exception e) {
            throw new RuntimeException("Failed to mark messages as read", e);
        }
        return ResponseEntity.ok("Messages marked as read successfully.");    
    }

    public Message updateLatestMessageForChat(String chatId) {
        Chat chat = chatService.getChat(chatId).block();
        Message latestMessage = null;
        if (chat != null) {
            latestMessage = messageService.getLatestMessage(chatId);
            if (latestMessage == null) {
                chat.setLastMessage(null);
                chat.setLastMessageTime(null);
                chatService.updateChat(chat);
                return null;
            }

            if(latestMessage.getContent() != "")
                chat.setLastMessage(latestMessage.getContent());
            else
                chat.setLastMessage(latestMessage.getAttachmentName());

            chat.setLastMessageTime(latestMessage.getSentAt());
            chatService.updateChat(chat);
        }
        return latestMessage;
    }

    @GetMapping("/{chatId}/unreadMsgs")
    public List<Message> getUnreadMessagesInChatByReaderId(@PathVariable String chatId, @RequestParam String readerId) {
        return messageService.getUnreadMessagesInChatByReaderId(chatId, readerId);
    }

    @PostMapping("/{userId}/save")
    public ResponseEntity<?> saveMessageForUser(@PathVariable String userId, @RequestBody Map<String, String> requestBody) {
        String messageId = requestBody.get("messageId");
        if (messageId == null || messageId.isBlank()) {
            return ResponseEntity.badRequest().body("Missing messageId in request");
        }

        try {
            userService.saveMessageForUser(userId, messageId);
            return ResponseEntity.ok("Message saved successfully.");
        } catch(Exception e) {
            return ResponseEntity.status(500).body("Failed to save message: " + e.getMessage());
        }
    }
}
