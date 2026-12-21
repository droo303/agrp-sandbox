package dev.sandbox.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** A test model that plays back replies and records what the loop sent it. Tests only: not AI. */
public class ScriptedModel implements AgentModel {

    public final List<List<ToolOutcome>> received = new ArrayList<>();
    private final Function<Integer, ModelReply> script;

    /** {@code script} gets the 1-based response number. */
    public ScriptedModel(Function<Integer, ModelReply> script) {
        this.script = script;
    }

    public static ScriptedModel of(ModelReply... replies) {
        return new ScriptedModel(i -> replies[i - 1]);
    }

    int responses() {
        return received.size();
    }

    @Override
    public String name() {
        return "scripted-test-model";
    }

    /** The model as Spring would inject it. */
    public static ObjectProvider<AgentModel> provider(AgentModel model) {
        return new StaticListableBeanFactory(java.util.Map.of("model", model)).getBeanProvider(AgentModel.class);
    }

    @Override
    public Session start(String prompt) {
        received.clear(); // every task plays the script from its first reply
        return results -> {
            received.add(results);
            ModelReply reply = script.apply(received.size());
            if (reply == null) {
                throw new ModelException("simulated API failure", null);
            }
            return reply;
        };
    }

    public static ModelReply code(String id, String code) {
        return ModelReply.toolUse(new ToolCall(id, AgentModel.EXECUTE_CODE, java.util.Map.of("code", code)));
    }

    public static ModelReply answer(String answer, String reason) {
        return ModelReply.text("{\"answer\":\"" + answer + "\",\"reason\":\"" + reason + "\"}");
    }
}
