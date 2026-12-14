package rundeckapp.config

import grails.plugins.mail.MailConfigurationProperties
import groovy.transform.CompileStatic
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.MutablePropertySources
import org.springframework.core.env.PropertySource
import org.springframework.core.io.FileSystemResource
import spock.lang.Specification

/**
 * Verifies the JavaMail socket timeout defaults shipped in {@code application.yml}.
 *
 * Without them a mail host that accepts the TCP connection but never sends its greeting
 * blocks the sending thread forever, holding a scheduler worker per notification and
 * preventing a clean shutdown. An operator value (rundeck-config.properties) must still win.
 *
 * The class is not {@code @CompileStatic}: that breaks Spock's rewriting of {@code then:} blocks,
 * so only the helper methods carry it.
 */
class MailTimeoutDefaultsSpec extends Specification {

    /**
     * Loads the application.yml property sources from the source tree.
     *
     * @return the property sources defined by application.yml
     */
    @CompileStatic
    private static List<PropertySource<?>> applicationYml() {
        File yml = new File('grails-app/conf/application.yml')
        if (!yml.isFile()) {
            yml = new File('rundeckapp/grails-app/conf/application.yml')
        }
        new YamlPropertySourceLoader().load('application.yml', new FileSystemResource(yml))
    }

    /**
     * Binds grails.mail from application.yml plus any extra (operator) properties.
     *
     * @param overrides properties that take precedence over application.yml
     * @return the bound mail configuration
     */
    @CompileStatic
    private static MailConfigurationProperties bind(Map<String, Object> overrides) {
        MutablePropertySources sources = new MutablePropertySources()
        if (overrides) {
            sources.addFirst(new MapPropertySource('operator', overrides))
        }
        applicationYml().each { PropertySource<?> ps -> sources.addLast(ps) }
        Binder binder = new Binder(ConfigurationPropertySources.from(sources))
        binder.bind(MailConfigurationProperties.PREFIX, MailConfigurationProperties)
                .orElseGet { new MailConfigurationProperties() }
    }

    def "application.yml defines finite smtp timeouts"() {
        when:
        Properties props = (Properties) bind([:]).props

        then:
        props.getProperty('mail.smtp.connectiontimeout') == '10000'
        props.getProperty('mail.smtp.timeout') == '30000'
        props.getProperty('mail.smtp.writetimeout') == '30000'
        props.getProperty('mail.smtps.timeout') == '30000'
    }

    def "an operator value overrides the default and the other defaults remain"() {
        when:
        Properties props = (Properties) bind(
                ['grails.mail.props.mail.smtp.timeout': '3000'] as Map<String, Object>
        ).props

        then:
        props.getProperty('mail.smtp.timeout') == '3000'
        props.getProperty('mail.smtp.connectiontimeout') == '10000'
        props.getProperty('mail.smtp.writetimeout') == '30000'
    }
}
