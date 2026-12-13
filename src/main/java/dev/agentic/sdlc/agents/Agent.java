package dev.agentic.sdlc.agents;

/**
 * One specialist worker in the SDLC graph. Each agent owns exactly one stage and returns one typed artifact.
 * Agents receive everything through {@link StageContext} and never touch the store or providers directly.
 */
public interface Agent {
    /** @return the id of the pipeline stage this agent implements (see {@code PipelineGraph}) */
    String stage();

    /**
     * Performs the stage's work for one attempt.
     *
     * @param ctx run state, upstream artifacts, feedback and services for this attempt
     * @return the artifact, its decisions and provenance, or a skip marker
     * @throws Exception any failure; the orchestrator records it and retries within the stage budget
     */
    StageOutput run(StageContext ctx) throws Exception;
}
