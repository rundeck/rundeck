package webhooks.plugins

import com.dtolabs.rundeck.core.plugins.Plugin
import com.dtolabs.rundeck.core.plugins.PluginRegistry
import org.springframework.beans.factory.ObjectProvider
import spock.lang.Specification

/**
 * Verifies that the webhook plugin factory defers touching the plugin registry until all singletons exist.
 */
class PluginFactoryBeanSpec extends Specification {

    @Plugin(name = 'test-webhook-plugin', service = 'WebhookEvent')
    static class AnnotatedPlugin {
    }

    static class PlainPlugin {
    }

    def "registry is not resolved before singletons are instantiated"() {
        given:
            ObjectProvider<PluginRegistry> provider = Mock(ObjectProvider)
            def factory = new PluginFactoryBean<AnnotatedPlugin>(AnnotatedPlugin)
            factory.rundeckPluginRegistry = provider
            factory.beanName = 'rundeckAppPlugin_AnnotatedPlugin'
        when:
            def obj = factory.getObject()
        then:
            obj instanceof AnnotatedPlugin
            0 * provider.getObject()
    }

    def "plugin is registered by provider name after singletons are instantiated"() {
        given:
            def map = [:]
            def registry = GroovyStub(PluginRegistry) {
                getPluginRegistryMap() >> map
            }
            ObjectProvider<PluginRegistry> provider = Mock(ObjectProvider) {
                getObject() >> registry
            }
            def factory = new PluginFactoryBean<AnnotatedPlugin>(AnnotatedPlugin)
            factory.rundeckPluginRegistry = provider
            factory.beanName = 'rundeckAppPlugin_AnnotatedPlugin'
        when:
            factory.afterSingletonsInstantiated()
        then:
            map == ['test-webhook-plugin': 'rundeckAppPlugin_AnnotatedPlugin']
    }

    def "a class without the plugin annotation never resolves the registry"() {
        given:
            ObjectProvider<PluginRegistry> provider = Mock(ObjectProvider)
            def factory = new PluginFactoryBean<PlainPlugin>(PlainPlugin)
            factory.rundeckPluginRegistry = provider
        when:
            factory.afterSingletonsInstantiated()
        then:
            0 * provider.getObject()
    }
}
