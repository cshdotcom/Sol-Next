package ai.sol.next.bg;

/** A single gesture's revocable lease. Must not call the helper or wait for UI. */
interface ISolInputGuard {
    boolean active();
}
