package io.speedle.steam.model;

/**
 * Logical orchestration phases matched against each CLI tool's strengths.
 */
public enum TaskPhase {
    /** Fast read-only Q&A, codebase search, and architectural explanation. */
    EXPLORE,
    /** Goal decomposition, dependency DAG construction, and interface design. */
    PLAN,
    /** Read-only architectural/interface design proposal before coding. */
    DESIGN,
    /** Concrete code editing, test writing, and build fixing in a workspace/worktree. */
    CODE,
    /** Independent verification of diffs against acceptance criteria. */
    REVIEW,
    /** Evaluating competing multi-CLI solutions in race/consensus mode. */
    JUDGE
}
