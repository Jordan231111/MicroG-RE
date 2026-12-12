// SPDX-License-Identifier: Apache-2.0
package com.google.android.gms.games.playergameevent;

import android.os.Bundle;
import org.microg.safeparcel.AutoSafeParcelable;

/** Wire representation for the Play Games player-event API. The clock is elapsedRealtime. */
public final class PlayerGameEvent extends AutoSafeParcelable {
    @Field(1) public long elapsedRealtimeMillis;
    @Field(2) public String eventName;
    @Field(3) public Bundle eventProperties;

    public static final Creator<PlayerGameEvent> CREATOR = findCreator(PlayerGameEvent.class);

    @Override public String toString() {
        return "PlayerGameEvent{redacted}";
    }
}
