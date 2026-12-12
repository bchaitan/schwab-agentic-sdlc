package dev.agentic.sdlc.agents;

public interface Agent {
    String stage();

    StageOutput run(StageContext ctx) throws Exception;
}
