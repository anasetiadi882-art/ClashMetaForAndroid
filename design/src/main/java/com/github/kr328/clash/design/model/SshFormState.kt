package com.github.kr328.clash.design.model

data class SshFormState(
    val target: String = "",
    val proxy: String = "",
    val sni: String = "",
    val payload: String = "",
    val modeIndex: Int = 0,
    val enhanced: Boolean = true,
)
