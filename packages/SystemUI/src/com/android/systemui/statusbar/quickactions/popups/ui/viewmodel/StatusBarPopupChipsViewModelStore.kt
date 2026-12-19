/*
 * Copyright (C) 2024-2026 Lunaris AOSP
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.statusbar.quickactions.popups.ui.viewmodel

import androidx.compose.runtime.snapshotFlow
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.statusbar.quickactions.popups.data.repository.DynamicIslandStateRepository
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps one activated [StatusBarPopupChipsViewModel] per display, so the status bar and the lock
 * screen island share the same state.
 *
 * The view model depends on per-display objects, so it is created with the factory of the display
 * subcomponent that asks for it first (the home status bar of that display).
 */
@SysUISingleton
class StatusBarPopupChipsViewModelStore
@Inject
constructor(
    @Application private val applicationScope: CoroutineScope,
    private val dynamicIslandStateRepository: DynamicIslandStateRepository,
) {
    private val viewModels = MutableStateFlow<Map<Int, StatusBarPopupChipsViewModel>>(emptyMap())

    @Synchronized
    fun forDisplay(
        displayId: Int,
        factory: StatusBarPopupChipsViewModel.Factory,
    ): StatusBarPopupChipsViewModel {
        viewModels.value[displayId]?.let {
            return it
        }
        val model = factory.create(displayId)
        viewModels.value = viewModels.value + (displayId to model)
        applicationScope.launch {
            try {
                coroutineScope {
                    launch { model.activate() }
                    snapshotFlow { model.dynamicIslandState }.collect {
                        dynamicIslandStateRepository.setState(displayId, it)
                    }
                }
            } finally {
                dynamicIslandStateRepository.removeDisplay(displayId)
            }
        }
        return model
    }

    /** The view model of [displayId], once the status bar of that display has created it. */
    fun observe(displayId: Int): Flow<StatusBarPopupChipsViewModel?> =
        viewModels.map { it[displayId] }.distinctUntilChanged()
}
