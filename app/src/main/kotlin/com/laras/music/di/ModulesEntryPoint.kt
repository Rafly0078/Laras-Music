package com.laras.music.di

import com.laras.music.modules.ModuleRegistry
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** for ui outside the modules' own view model, like a module page standing in for one of laras's, which would otherwise start a whole modules screen's work */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface ModulesEntryPoint {
    fun moduleRegistry(): ModuleRegistry
}
