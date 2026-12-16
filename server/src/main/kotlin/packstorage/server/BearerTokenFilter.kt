package packstorage.server

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Order(Ordered.HIGHEST_PRECEDENCE)
class BearerTokenFilter(
    @Value("\${packstorage.auth.token-file:}") tokenFile: String,
) : OncePerRequestFilter() {
    private val expectedToken = readToken(tokenFile)

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        if (!isAuthorized(request)) {
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
            response.status = HttpServletResponse.SC_UNAUTHORIZED
            return
        }
        filterChain.doFilter(request, response)
    }

    private fun isAuthorized(request: HttpServletRequest): Boolean {
        val headers = request.getHeaders(HttpHeaders.AUTHORIZATION)
        if (!headers.hasMoreElements()) return false
        val header = headers.nextElement()
        if (headers.hasMoreElements() || !header.startsWith("Bearer ", ignoreCase = true)) return false

        val suppliedToken = header.substringAfter(' ').trimStart(' ')
        return MessageDigest.isEqual(expectedToken, suppliedToken.toByteArray())
    }

    private fun readToken(tokenFile: String): ByteArray {
        require(tokenFile.isNotBlank()) { "packstorage.auth.token-file must specify a file" }
        return Files.newBufferedReader(Path.of(tokenFile)).use { reader ->
            val token = reader.readLine()
            require(token != null && token.matches(Regex("[A-Za-z0-9._~+/-]+=*")) && reader.readLine() == null) {
                "packstorage.auth.token-file must contain a single Bearer token"
            }
            token.toByteArray()
        }
    }
}
