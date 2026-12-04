package ir.mehdiyasinzadeh.aiops.rca;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.stereotype.Component;

import java.util.List;

/** {@link RcaModel} backed by Spring AI's ChatClient talking to a local Ollama server. */
@Component
public class SpringAiRcaModel implements RcaModel {

    private final ChatClient chatClient;

    public SpringAiRcaModel(ChatClient.Builder builder) {
        this.chatClient = builder.build();
    }

    @Override
    public String complete(List<ChatTurn> conversation) {
        List<Message> messages = conversation.stream().<Message>map(turn -> switch (turn.role()) {
            case SYSTEM -> new SystemMessage(turn.text());
            case USER -> new UserMessage(turn.text());
            case ASSISTANT -> new AssistantMessage(turn.text());
        }).toList();

        // Model, temperature and context size come from spring.ai.ollama.chat.options.*;
        // the JSON schema is enforced by Ollama (structured outputs).
        String content = chatClient.prompt()
                .messages(messages)
                .options(OllamaChatOptions.builder().format(RcaPrompts.SCHEMA))
                .call()
                .content();
        return content == null ? "" : content;
    }
}
