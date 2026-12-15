package cloud.mallne.dicentra.synapse.routes

import cloud.mallne.dicentra.aviator.core.AviatorExtensionSpec
import cloud.mallne.dicentra.aviator.core.AviatorExtensionSpec.`x-dicentra-aviator`
import cloud.mallne.dicentra.aviator.core.AviatorExtensionSpec.`x-dicentra-aviator-pluginMaterialization`
import cloud.mallne.dicentra.aviator.core.AviatorExtensionSpec.`x-dicentra-aviator-serviceDelegateCall`
import cloud.mallne.dicentra.aviator.model.ServiceLocator
import cloud.mallne.dicentra.aviator.plugin.adapter.json.JsonAdapter
import cloud.mallne.dicentra.synapse.model.*
import cloud.mallne.dicentra.synapse.model.Security
import cloud.mallne.dicentra.synapse.model.Server
import cloud.mallne.dicentra.synapse.model.dto.APIServiceDTO
import cloud.mallne.dicentra.synapse.service.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.openapi.*
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.testing.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.r2dbc.SchemaUtils
import org.junit.Assume.assumeTrue
import org.koin.dsl.module
import org.koin.ktor.plugin.Koin
import java.net.InetAddress
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/** Uses the real Catalyst route and database; the provider transport alone is mocked. */
class CatalystScopedDatabaseIntegrationTest {
    @Test
    fun `only the scoped member can execute a registered provider`() = runBlocking {
        val url = System.getenv("CATALYST_TEST_DATABASE_URL")
        assumeTrue("Set CATALYST_TEST_DATABASE_URL to a disposable database", !url.isNullOrBlank())
        val username = System.getenv("CATALYST_TEST_DATABASE_USER") ?: "postgres"
        val password = System.getenv("CATALYST_TEST_DATABASE_PASSWORD") ?: "postgres"
        Flyway.configure().dataSource("jdbc:$url", username, password)
            .locations("classpath:synapse/migration").load().migrate()
        val config = SynapseConfig(
            security = Security(groups = SecurityGroups()),
            data = Database(url = requireNotNull(url), user = username, password = password, schema = "public"),
            server = Server(cors = ServerCors()),
            catalyst = Catalyst(anonymous = true),
        )
        val db = DatabaseService(config)
        val services = APIDBService()
        val scopes = ScopeService()
        db { SchemaUtils.create(APIDBService.APIServiceData, ScopeService.Scopes) }

        val locator = ServiceLocator("scoped-${UUID.randomUUID()}")
        val operation = Operation.build {
            operationId = "getScoped"
            `x-dicentra-aviator-serviceDelegateCall` = locator
            `x-dicentra-aviator-pluginMaterialization` = mapOf(JsonAdapter.identity to JsonObject(emptyMap()))
        }
        val definition = OpenApiDoc.build {
            `x-dicentra-aviator` = AviatorExtensionSpec.SpecVersion
            info = OpenApiInfo(title = "scoped provider", version = "1")
            servers { server("https://provider.example") }
        }.copy(paths = mapOf("/data" to ReferenceOr.Value(PathItem(get = operation))))
        db { services.create(APIServiceDTO(id = UUID.randomUUID().toString(), serviceDefinition = definition, scope = "user:alice")) }

        var calls = 0
        val executor = CatalystExecutor(
            listOf(JsonAdapterCatalystContribution()),
            client = HttpClient(MockEngine {
                calls++
                respond("{\"value\":7}", headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }),
            allowedHosts = listOf("provider.example"),
            resolveProviderHost = { listOf(InetAddress.getByName("8.8.8.8")) },
        )
        try {
            testApplication {
                application {
                    install(Koin) {
                        modules(module {
                            single { config }
                            single { db }
                            single { services }
                            single { scopes }
                            single { CatalystActionResolver() }
                            single { executor }
                        })
                    }
                    install(ContentNegotiation) { json() }
                    install(Authentication) {
                        bearer {
                            authenticate { credential ->
                                when (credential.token) {
                                    "alice", "bob" -> User(credential.token, "test@example.test", credential.token, access = User.AccessLevels())
                                    else -> null
                                }
                            }
                        }
                    }
                    catalyst()
                }
                val path = "/catalyst/${CatalystActionSelector.encode(locator)}"
                suspend fun request(token: String? = null) = client.post(path) {
                    if (token != null) bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody("{}")
                }
                assertEquals(HttpStatusCode.NotFound, request().status)
                assertEquals(HttpStatusCode.NotFound, request("bob").status)
                assertEquals(0, calls)
                val authorized = request("alice")
                assertEquals(HttpStatusCode.OK, authorized.status)
                assertEquals("""[{"value":7}]""", authorized.bodyAsText())
                assertEquals(1, calls)
            }
        } finally {
            executor.close()
        }
    }
}
