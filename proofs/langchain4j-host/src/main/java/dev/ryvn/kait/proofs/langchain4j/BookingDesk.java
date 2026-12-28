package dev.ryvn.kait.proofs.langchain4j;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;

/** The booking desk: a guest writes to it, and the model behind it answers and calls the tools. */
public interface BookingDesk {
    String chat(String message);

    static BookingDesk open(ChatModel model, Object tools) {
        return AiServices.builder(BookingDesk.class).chatModel(model).tools(tools).build();
    }
}
