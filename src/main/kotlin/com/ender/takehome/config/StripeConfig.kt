package com.ender.takehome.config

import com.stripe.Stripe
import jakarta.annotation.PostConstruct
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Configuration

@Configuration
@ConfigurationProperties(prefix = "stripe")
data class StripeConfig(
    var secretKey: String = "",
    var webhookSecret: String = "",
) {
    @PostConstruct
    fun init() {
        Stripe.apiKey = secretKey
    }
}
