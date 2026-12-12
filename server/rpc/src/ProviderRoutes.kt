package kinuvo.server.rpc

import kinuvo.protocol.provider.ProviderOperations
import kinuvo.server.attempt

internal fun RouteBuilder.providerRoutes() = with(ProviderOperations) {
    bind(Models) { server.modelCatalog(it.refresh) }
    bind(DiscoverEndpoint) { val endpoints = server.customEndpoints(); attempt { endpoints.discover(it) } }
    bind(SaveEndpoint) { val endpoints = server.customEndpoints(); attempt { endpoints.save(it) }.also { server.logins.refresh() } }
    bind(List) { server.logins.list() }
    bind(ApiKey) { server.logins.saveApiKey(it.provider, it.value) }
    bind(SignIn) { server.logins.signIn(it.provider, it.redirectUri, it.anotherAccount, it.requestConsent) }
    bind(SignInCancel) { server.logins.cancelSignIn(it.provider) }
    bind(SignInComplete) { server.logins.completeSignIn(it.provider, it.callbackUrl) }
    bind(Login) { server.logins.login(it.provider) }
    bind(Logout) { server.logins.logout(it.provider) }
    bind(Download) { server.logins.download(it.provider, it.model) }
    bind(CancelDownload) { server.logins.cancelDownload(it.provider) }
    bind(RemoveModel) { server.logins.removeModel(it.provider, it.model) }
    bind(ImageModel) { server.admin.imageModel() }
    bind(SaveImageModel) { server.admin.saveImageModel(it).also { server.capabilitiesChanged() } }
}
