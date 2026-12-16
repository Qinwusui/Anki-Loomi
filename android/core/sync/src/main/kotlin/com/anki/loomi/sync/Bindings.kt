package com.anki.loomi.sync

import com.anki.loomi.model.*
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.core.module.dsl.viewModel
/** 注册本模块的构造器及作用域。 */
class SyncBindings : KoinModuleProvider {
    override val bindings: Module = module {
        single { Sync(get(), get(), get(), get()) }
        single { Reporter(get(), get(), get(), get(), get(), get()) }
        single { CycleAlerts(get(), get()) }
        single { MediaTransfers(get(), get(), get(), get(), get()) }
    }
}
