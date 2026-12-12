package com.couscouscorp.livechat.linking

/** Un Livechat lié : le token du bot + l'identité de l'utilisateur et ses serveurs. */
data class Account(
    val userId: String,
    val botToken: String,
    val guildIds: List<String>,
    val label: String
) {
    val id: String get() = userId + "|" + botToken.takeLast(12)
}
