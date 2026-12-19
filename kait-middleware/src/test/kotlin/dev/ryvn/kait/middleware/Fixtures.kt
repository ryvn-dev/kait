package dev.ryvn.kait.middleware

import kotlinx.serialization.Serializable

@Serializable
data class CityInput(val city: String)

@Serializable
data class CreateOrder(val storeId: String, val requestId: String)

data class Caller(val canOrder: Boolean)

data class RequestContext(val userId: String, val tenantId: String)
