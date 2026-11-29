package tbh.chat_app.dto.message;

import java.util.List;

public record MessageReadReceiptRequest(List<String> messageIds) {
}
