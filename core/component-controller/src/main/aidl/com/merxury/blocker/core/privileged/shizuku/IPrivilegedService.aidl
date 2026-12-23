// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.privileged.shizuku;

import com.merxury.blocker.core.privileged.CallBytes;

// Blocker's Shizuku user service: runs privileged calls that must run in a privileged process.
interface IPrivilegedService {
    // Runs the call that marshallCall wrote and returns its outcome from encodeOutcome. Both may
    // travel through a pipe, so neither is bound by the binder transaction size.
    CallBytes run(in CallBytes call) = 1;

    // Probes whether `su` from this shell process can start a uid 0 root helper (e.g. userdebug).
    boolean checkSuRoot() = 2;

    // Runs any PrivilegedCall inside the `su`-elevated uid 0 root helper process.
    CallBytes runAsSuRoot(in CallBytes call) = 3;

    // Shizuku sends this transaction to stop the service.
    void destroy() = 16777114;
}
