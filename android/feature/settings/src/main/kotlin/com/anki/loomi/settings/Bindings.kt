package com.anki.loomi.settings

import com.anki.loomi.model.*
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.core.module.dsl.viewModel
/** 注册本模块的构造器及作用域。 */
class SettingsBindings : KoinModuleProvider {
    override val bindings: Module = module {
        viewModel { MyViewModel(get(), get(), get()) }
        viewModel { SettingsViewModel(get(), get(), get(), get(), get(), get()) }
    }
}
