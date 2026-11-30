/*
 * Copyright 2019 Rundeck, Inc. (http://rundeck.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package webhooks.plugins

import com.dtolabs.rundeck.core.plugins.Plugin
import com.dtolabs.rundeck.core.plugins.PluginRegistry
import org.springframework.beans.factory.BeanNameAware
import org.springframework.beans.factory.FactoryBean
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.beans.factory.annotation.Autowired

/**
 * Creates rundeck plugins as bean instances and registers them to the registry
 * @param <T>
 */
/**
 * Factory bean for a webhook event plugin. Registers the plugin's bean name in the plugin registry once every
 * singleton has been created, rather than while this factory is being initialised: resolving the registry eagerly
 * made this bean the entry point of a startup cycle (registry -> service loader -> framework -> ... -> license
 * storage tree reading the half-built registry) whenever nothing else had built that graph first.
 */
class PluginFactoryBean<T> implements FactoryBean<T>, SmartInitializingSingleton, BeanNameAware {

    Closure maker
    Class<?> objectType
    boolean singleton
    String beanName
    String provider

    /** Resolved only after all singletons exist, so this bean never forces the registry's creation. */
    @Autowired
    ObjectProvider<PluginRegistry> rundeckPluginRegistry

    PluginFactoryBean(final Class<?> objectType) {
        this.objectType = objectType
    }

    /**
     * Registers the plugin under its provider name, after the context has created every singleton.
     */
    @Override
    void afterSingletonsInstantiated() {
        def annotation = objectType.getAnnotation(Plugin)
        if (annotation) {
            rundeckPluginRegistry.getObject().pluginRegistryMap.putIfAbsent(annotation.name(), beanName)
        }
    }

    @Override
    T getObject() throws Exception {
        if (maker) {
            return (T) maker.call()
        } else {
            //no-arg constructor
            return objectType.getConstructor().newInstance()
        }
    }
}

