package com.anki.loomi.auth

import com.anki.loomi.model.*
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.core.module.dsl.viewModel
/** 注册本模块的构造器及作用域。 */
class AuthBindings : KoinModuleProvider {
    override val bindings: Module = module {
        viewModel { AuthViewModel(get(), get()) }
        viewModel { GenderViewModel(get()) }
    }
}
