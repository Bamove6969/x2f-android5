package com.x2f.demo.core.network

import kotlinx.serialization.Serializable

/** `POST /v1/nudges` body: [to] the trader's public name (tradeTag), [context] the shared trade's code. */
@Serializable
data class NudgeRequest(val to: String, val context: String)
