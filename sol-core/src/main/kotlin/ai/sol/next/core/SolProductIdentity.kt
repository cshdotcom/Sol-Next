package ai.sol.next.core

/** Product identity for platform-neutral integrations. Android binds its generated build version at startup. */
object SolProductIdentity {
    @Volatile var versionName: String = "0.3.7"
}
