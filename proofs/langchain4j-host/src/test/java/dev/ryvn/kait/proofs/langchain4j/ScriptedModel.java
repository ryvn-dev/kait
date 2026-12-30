package dev.ryvn.kait.proofs.langchain4j;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;

/** A model without a key or a network: it calls the one tool of the desk for b1, and then says what the tool said. */
// region model
class ScriptedModel implements ChatModel {
    @Override
    public ChatResponse doChat(ChatRequest request) {
        var last = request.messages().get(request.messages().size() - 1);
        var tool = request.toolSpecifications().get(0).name(); // the desk has one
        var reply = last instanceof ToolExecutionResultMessage result
            ? AiMessage.from(result.text())
            : AiMessage.from(ToolExecutionRequest.builder().id("1").name(tool).arguments("{\"booking\": \"b1\"}").build());
        return ChatResponse.builder().aiMessage(reply).build();
    }
}
// endregion
