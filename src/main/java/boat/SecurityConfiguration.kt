package boat

import boat.web.ProgressController
import boat.web.WebPages
import boat.web.admin.AdminPages
import boat.security.CachedAuthenticationProvider
import boat.security.User
import boat.web.admin.AdminController
import org.springframework.security.authorization.AuthenticatedAuthorizationManager
import org.springframework.security.authorization.AuthorityAuthorizationManager
import org.springframework.security.authorization.AuthorizationManagers
import boat.security.CrossSiteRequestFilter
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.security.authentication.AuthenticationManager
import org.springframework.security.config.Customizer
import org.springframework.security.config.annotation.authentication.builders.AuthenticationManagerBuilder
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter
import org.springframework.security.web.firewall.HttpFirewall
import org.springframework.security.web.firewall.StrictHttpFirewall
import java.security.MessageDigest
import java.util.Base64

@Configuration
@EnableWebSecurity
class SecurityConfiguration(private val cachedAuthenticationProvider: CachedAuthenticationProvider) {

    @Bean
    @Throws(Exception::class)
    fun securityFilterChain(http: HttpSecurity, authManager: AuthenticationManager): SecurityFilterChain {
        http
            .cors { it.disable() }
            .sessionManagement { session ->
                session.sessionCreationPolicy(SessionCreationPolicy.STATELESS)
            }
            // no tokens, see CrossSiteRequestFilter
            .csrf { csrf -> csrf.disable() }
            .addFilterBefore(CrossSiteRequestFilter(), UsernamePasswordAuthenticationFilter::class.java)
            .authenticationManager(authManager)
            .authorizeHttpRequests { authorize ->
                authorize
                    .requestMatchers(HttpMethod.OPTIONS).permitAll()
                    .requestMatchers("/boat/shutdown", "/").permitAll()
                    .requestMatchers("/boat/admin", "/boat/admin/**").hasRole("ADMIN")
                    .requestMatchers("/boat/api/transcription", "/boat/api/transcription/**").hasAnyRole(User.TRANSCRIBER_ROLE, AdminController.ADMIN_ROLE)
                    // the users of the transcription clients get nothing else
                    .anyRequest().access(
                        AuthorizationManagers.allOf(
                            AuthenticatedAuthorizationManager.authenticated(),
                            AuthorizationManagers.not(AuthorityAuthorizationManager.hasRole(User.TRANSCRIBER_ROLE)),
                        )
                    )
            }
            .httpBasic(Customizer.withDefaults())
            .headers { headers -> headers.contentSecurityPolicy { it.policyDirectives(CONTENT_SECURITY_POLICY) } }

        return http.build()
    }

    companion object {
        private fun sha256Source(script: String): String =
            "'sha256-" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(script.toByteArray(Charsets.UTF_8))) + "'"

        /**
         * The pages are html of their own with names of search sites and hosters in them. They are escaped, should
         * something slip through anyway it can't run a script: the only scripts are the confirmations of the delete,
         * clear queue and stop subscription buttons, the progress of the rename run and the update of the transfers (by their hashes, the update may load the transfers from boat only: `connect-src 'self'`), styles are inline, forms only go to boat and no other site can show boat in a frame.
         * Images only come from the poster hosts of TMDB and TVDB (the posters of a search with few results), and the
         * empty `data:` icon of the pages, which saves the browser asking for /favicon.ico.
         */
        internal val CONTENT_SECURITY_POLICY = "default-src 'none'; style-src 'unsafe-inline'; img-src data: ${WebPages.POSTER_HOSTS.joinToString(" ")}; " +
                "script-src 'unsafe-hashes' ${sha256Source(WebPages.CONFIRM_DELETE_SCRIPT)} ${sha256Source(AdminPages.CONFIRM_DELETE_FILE_SCRIPT)} ${sha256Source(WebPages.CONFIRM_CLEAR_QUEUE_SCRIPT)} ${sha256Source(AdminPages.CONFIRM_CLEAN_DUPLICATES_SCRIPT)} ${sha256Source(AdminPages.CONFIRM_DELETE_IDENTICAL_SUBTITLES_SCRIPT)} ${sha256Source(AdminPages.CONFIRM_SOLVE_DUPLICATES_SCRIPT)} ${sha256Source(AdminPages.CONFIRM_DELETE_LEFTOVER_SUBTITLES_SCRIPT)} ${sha256Source(AdminPages.CONFIRM_RENAME_SCRIPT)} ${sha256Source(AdminPages.CONFIRM_RENAME_ALL_SCRIPT)} ${sha256Source(WebPages.CONFIRM_OTHER_YEAR_SCRIPT)} ${sha256Source(AdminPages.CONFIRM_DELETE_AND_QUEUE_SCRIPT)} ${sha256Source(AdminPages.CONFIRM_DELETE_UNCLEAR_SUBTITLES_SCRIPT)} ${sha256Source(AdminPages.RENAME_PROGRESS_SCRIPT)} ${sha256Source(WebPages.CONFIRM_STOP_SUBSCRIPTION_SCRIPT)} ${sha256Source(ProgressController.TRANSFERS_REFRESH_SCRIPT)} ${sha256Source(AdminPages.CONFIRM_RESTART_NOW_SCRIPT)} ${sha256Source(AdminPages.CONFIRM_DELETE_FOLDER_SCRIPT)} ${sha256Source(AdminPages.CONFIRM_DELETE_UNWANTED_FILES_SCRIPT)} ${sha256Source(AdminPages.SELECT_ALL_DUPLICATES_SCRIPT)}; connect-src 'self'; " +
                "form-action 'self'; frame-ancestors 'none'; base-uri 'none'"
    }

    @Bean
    fun httpFirewall(): HttpFirewall {
        val firewall = StrictHttpFirewall()
        firewall.setAllowedHttpMethods(
            listOf(
                "GET", "HEAD", "POST", "PUT", "DELETE", "OPTIONS",
                "PATCH", "PROPFIND", "MKCOL", "MOVE", "COPY",
                "LOCK", "UNLOCK", "PROPPATCH"
            )
        )
        return firewall
    }

    @Bean
    fun authManager(http: HttpSecurity): AuthenticationManager {
        val builder = http.getSharedObject(AuthenticationManagerBuilder::class.java)
        builder.authenticationProvider(cachedAuthenticationProvider)
        return builder.build()
    }
}