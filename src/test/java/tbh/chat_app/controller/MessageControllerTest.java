package tbh.chat_app.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;

import reactor.core.publisher.Mono;
import tbh.chat_app.config.jwt.UserPrincipal;
import tbh.chat_app.dto.message.MessageReadReceiptRequest;
import tbh.chat_app.model.Chat;
import tbh.chat_app.model.Message;
import tbh.chat_app.service.ChatService;
import tbh.chat_app.service.MessageService;

class MessageControllerTest {

    private MessageController controller;
    private ChatService chatService;
    private MessageService messageService;
    private SimpMessagingTemplate messagingTemplate;
    private Chat chat;
    private UserPrincipal reader;
    private UsernamePasswordAuthenticationToken authenticatedReader;

    @BeforeEach
    void setUp() {
        controller = new MessageController();
        chatService = mock(ChatService.class);
        messageService = mock(MessageService.class);
        messagingTemplate = mock(SimpMessagingTemplate.class);
        ReflectionTestUtils.setField(controller, "chatService", chatService);
        ReflectionTestUtils.setField(controller, "messageService", messageService);
        ReflectionTestUtils.setField(controller, "messagingTemplate", messagingTemplate);

        chat = new Chat();
        chat.setChatId("chat-1");
        chat.setParticipants(List.of("sender-1", "reader-1"));
        chat.setUnreadCounts(new HashMap<>(Map.of("reader-1", 2)));
        when(chatService.getChat("chat-1")).thenReturn(Mono.just(chat));
        reader = new UserPrincipal("reader-1", "reader@example.com", "", List.of());
        authenticatedReader = new UsernamePasswordAuthenticationToken(
                reader, null, reader.getAuthorities());
    }

    @Test
    void persistsVisibleMessageReadAndBroadcastsReceipt() {
        Message message = message("message-1", "sender-1", "chat-1", new ArrayList<>());
        when(messageService.findById("message-1")).thenReturn(message);

        controller.markMessagesAsRead(
                "chat-1",
                new MessageReadReceiptRequest(List.of("message-1", "message-1")),
                authenticatedReader);

        assertEquals(List.of("reader-1"), message.getReadBy());
        assertEquals(1, chat.getUnreadCounts().get("reader-1"));
        verify(messageService).saveMessage(message);
        verify(chatService).updateChat(chat);
        var eventCaptor = org.mockito.ArgumentCaptor.forClass(Object.class);
        verify(messagingTemplate).convertAndSend(eq("/topic/chat/chat-1"), eventCaptor.capture());
        assertEquals(
                Map.of(
                        "type", "MESSAGE_READ",
                        "chatId", "chat-1",
                        "readerId", "reader-1",
                        "messageIds", List.of("message-1")),
                eventCaptor.getValue());
    }

    @Test
    void ignoresMessagesFromAnotherChatAndTheReadersOwnMessages() {
        when(messageService.findById("foreign-message"))
                .thenReturn(message("foreign-message", "sender-1", "another-chat", new ArrayList<>()));
        when(messageService.findById("own-message"))
                .thenReturn(message("own-message", "reader-1", "chat-1", new ArrayList<>()));

        controller.markMessagesAsRead(
                "chat-1",
                new MessageReadReceiptRequest(List.of("foreign-message", "own-message")),
                authenticatedReader);

        verify(messageService, never()).saveMessage(org.mockito.ArgumentMatchers.any());
        verifyNoInteractions(messagingTemplate);
    }

    @Test
    void rejectsReadersWhoAreNotChatParticipants() {
        UserPrincipal outsider = new UserPrincipal("outsider", "outside@example.com", "", List.of());
        var authenticatedOutsider = new UsernamePasswordAuthenticationToken(
                outsider, null, outsider.getAuthorities());

        assertThrows(
                AccessDeniedException.class,
                () -> controller.markMessagesAsRead(
                        "chat-1",
                        new MessageReadReceiptRequest(List.of("message-1")),
                        authenticatedOutsider));

        verify(messageService, never()).findById("message-1");
        verifyNoInteractions(messagingTemplate);
    }

    private Message message(String id, String senderId, String chatId, List<String> readBy) {
        Message message = new Message();
        message.setMessageId(id);
        message.setSenderId(senderId);
        message.setChatId(chatId);
        message.setReadBy(readBy);
        return message;
    }
}
