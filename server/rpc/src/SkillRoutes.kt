package kinuvo.server.rpc

import kinuvo.protocol.skill.SkillOperations

internal fun RouteBuilder.skillRoutes() = with(SkillOperations) {
    bind(List) { server.admin.skills(it.agentId) }
    bind(Get) { server.admin.skill(it.agentId, it.name, it.scope) }
    bind(Save) { server.admin.saveSkill(it) }
    bind(Delete) { server.admin.deleteSkill(it) }
}
