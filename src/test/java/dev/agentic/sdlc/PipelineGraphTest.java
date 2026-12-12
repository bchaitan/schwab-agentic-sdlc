package dev.agentic.sdlc;

import dev.agentic.sdlc.graph.ApprovalPolicy;
import dev.agentic.sdlc.graph.PipelineGraph;
import dev.agentic.sdlc.graph.StageSpec;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PipelineGraphTest {

    @Test
    void defaultGraphIsAValidDagWithParallelBranchesAndAJoin() {
        PipelineGraph g = PipelineGraph.defaultSdlc();
        List<String> order = g.topologicalOrder();
        assertThat(order.get(0)).isEqualTo(PipelineGraph.REQUIREMENTS);
        assertThat(order.get(order.size() - 1)).isEqualTo(PipelineGraph.RELEASE);
        assertThat(order.indexOf(PipelineGraph.PLAN)).isGreaterThan(order.indexOf(PipelineGraph.IMPACT)).isGreaterThan(0);
        assertThat(g.get(PipelineGraph.RELEASE).dependsOn()).containsExactlyInAnyOrder(PipelineGraph.TEST, PipelineGraph.SECURITY, PipelineGraph.DOCS);
        assertThat(g.descendants(PipelineGraph.DESIGN)).containsExactly(PipelineGraph.PLAN, PipelineGraph.IMPLEMENT,
                PipelineGraph.TEST, PipelineGraph.SECURITY, PipelineGraph.DOCS, PipelineGraph.RELEASE);
        assertThat(g.get(PipelineGraph.TEST).feedbackTarget()).isEqualTo(PipelineGraph.IMPLEMENT);
    }

    @Test
    void rejectsCyclesUnknownDependenciesAndInvalidFeedbackEdges() {
        assertThatThrownBy(() -> new PipelineGraph(List.of(
                StageSpec.of("a", List.of("b"), false, 1, ApprovalPolicy.NONE),
                StageSpec.of("b", List.of("a"), false, 1, ApprovalPolicy.NONE)))).hasMessageContaining("cycle");
        assertThatThrownBy(() -> new PipelineGraph(List.of(
                StageSpec.of("a", List.of("ghost"), false, 1, ApprovalPolicy.NONE)))).hasMessageContaining("unknown");
        assertThatThrownBy(() -> new PipelineGraph(List.of(
                StageSpec.of("a", List.of(), false, 1, ApprovalPolicy.NONE),
                StageSpec.of("b", List.of(), false, 1, ApprovalPolicy.NONE).withFeedbackTarget("a")))).hasMessageContaining("ancestor");
    }

    @Test
    void approvalPolicyIsRiskBased() {
        assertThat(ApprovalPolicy.NONE.requiresApproval(dev.agentic.sdlc.graph.Risk.HIGH)).isFalse();
        assertThat(ApprovalPolicy.HIGH_ONLY.requiresApproval(dev.agentic.sdlc.graph.Risk.MEDIUM)).isFalse();
        assertThat(ApprovalPolicy.HIGH_ONLY.requiresApproval(dev.agentic.sdlc.graph.Risk.HIGH)).isTrue();
        assertThat(ApprovalPolicy.MEDIUM_OR_HIGHER.requiresApproval(dev.agentic.sdlc.graph.Risk.MEDIUM)).isTrue();
        assertThat(ApprovalPolicy.ALWAYS.requiresApproval(dev.agentic.sdlc.graph.Risk.LOW)).isTrue();
    }
}
