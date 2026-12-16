package com.anki.loomi.home

import com.anki.loomi.model.*
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.core.module.dsl.viewModel
/** 注册本模块的构造器及作用域。 */
class HomeBindings : KoinModuleProvider {
    override val bindings: Module = module {
        viewModel { BasemapViewModel(get()) }
        viewModel { HomeViewModel(get(), get(), get(), get(), get(), get()) }
    }
}
