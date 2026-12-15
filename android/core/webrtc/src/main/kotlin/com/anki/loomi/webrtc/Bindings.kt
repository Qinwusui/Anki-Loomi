package com.anki.loomi.webrtc

import com.anki.loomi.model.*
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.core.module.dsl.viewModel
/** 注册本模块的构造器及作用域。 */
class WebrtcBindings : KoinModuleProvider {
    override val bindings: Module = module {
        single<Calls> { Rtc(get(), get(), get()) }
    }
}
