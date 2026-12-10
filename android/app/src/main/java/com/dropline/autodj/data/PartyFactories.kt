package com.dropline.autodj.data

import android.content.Context
import com.dropline.autodj.party.PartyManager
import com.dropline.autodj.state.PartyApi
import com.dropline.core.engine.MixEngine
import kotlinx.coroutines.CoroutineScope

/** Listen Together: `com.dropline.autodj.party.PartyManager` (owned by the party agent). */
class AndroidPartyFactory(private val context: Context) : PartyFactory {
    override fun create(engine: () -> MixEngine?, scope: CoroutineScope): PartyApi =
        PartyManager(context.applicationContext, engine, scope)
}
