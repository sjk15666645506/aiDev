package com.deepseek.demo.service;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.response.ChatResponse;

import java.util.List;
import java.util.function.Consumer;

public interface ILlmService {
    String chat(String userMessage);
    String chatWithSystem(String systemPrompt, String userMessage);
    ChatResponse chat(List<ChatMessage> messages);
    ChatResponse chatWithTools(List<ChatMessage> messages, List<ToolSpecification> tools);
    void chatStream(String userMessage, Consumer<String> onContent);
}
