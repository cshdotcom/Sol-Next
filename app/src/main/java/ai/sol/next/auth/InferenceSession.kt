// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import ai.sol.next.auth.SolAccountAuthManager.SolUserAccount

// A /me refresh can replace the profile object during a long model turn.
// Only display name and avatar changes are presentation-only. Keep the
// login, credentials, entitlements and any future fields pinned.
internal fun SolUserAccount?.sameInferenceSession(now: SolUserAccount?): Boolean {
    if (this === now) return true
    if (this == null || now == null || uid.isBlank() || sessionToken.isBlank() || loggedInAtMs <= 0L) return false
    return copy(displayName = now.displayName, avatarInitial = now.avatarInitial) == now
}
