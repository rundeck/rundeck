package org.rundeck.app.config

import com.dtolabs.rundeck.core.config.Features
import groovy.transform.CompileStatic

/**
 * Describe configuration for feature flags
 */
@CompileStatic
class FeatureFlagConfigurable implements SystemConfigurable {
    List<SysConfigProp> systemConfigProps = [
        featureConfig(
            Features.MULTILINE_JOB_OPTIONS,
            "Multiline Job Options (Beta)",
            "(Beta Feature) Enable support for multiline job options in job definitions and the GUI.",
            'app_admin'
        ),
        featureConfig(
            Features.EARLY_ACCESS_JOB_CONDITIONAL,
            "Enable Job Conditional Step (Beta)",
            "(Beta Feature) Enable support for conditional steps in job definitions and the GUI.",
            'app_admin',
            'Early Access'
        ),
        guiConfig(
            'rundeck.feature.guiAceEditorMinLines',
            'Code Editor - Minimum Lines',
            'Minimum number of visible lines in the ACE code editor rendered inside plugin configuration forms. Set to 0 (default) to make the editor manually resizable via drag handle instead of auto-sizing to a fixed number of lines.',
            '0',
            'Integer'
        ),
        guiConfig(
            'rundeck.feature.guiAceEditorMaxLines',
            'Code Editor - Maximum Lines',
            'Maximum number of visible lines in the ACE code editor rendered inside plugin configuration forms. Set to 0 for unlimited (default).',
            '0',
            'Integer'
        ),
        scmSecurityConfig(
            'rundeck.scm.git.allowedSchemes',
            'String',
            '',
            'Git SCM allowed URL schemes',
            'Comma-separated Git URL schemes for SCM import and export, for example https,http,ssh. ' +
                'ssh includes ssh:// and git@host:path. file includes file:// and local paths. ' +
                'Leave blank for no restriction; a blank value does not reject every scheme. ' +
                'Applies on the next Git operation, without a restart. ' +
                'A non-blank value overrides framework.properties.'
        ),
        scmSecurityConfig(
            'rundeck.scm.git.blockInternalAddresses',
            'Boolean',
            'false',
            'Block internal addresses for Git SCM',
            'When enabled, Git SCM rejects hosts that resolve to loopback, link-local, or private addresses, including HTTP redirects. ' +
                'Leave disabled for existing internal Git servers. ' +
                'Applies on the next Git operation, without a restart. ' +
                'A value saved here overrides framework.properties.'
        ),
        remoteUrlConfig(
            'rundeck.jobs.options.remoteUrl.blockInternalAddresses',
            'Boolean',
            'true',
            'Block internal addresses for remote option URLs',
            'When enabled (default), remote job option URLs are rejected when their host resolves to a ' +
                'loopback, link-local, private or other internal address, including on redirects.'
        ),
        remoteUrlConfig(
            'rundeck.jobs.options.remoteUrl.allowedHosts',
            'String',
            '',
            'Allowed hosts for remote option URLs',
            'Comma-separated host names, IP addresses or CIDR ranges that remain reachable when internal ' +
                'addresses are blocked. Host names match exactly.'
        ),
        remoteUrlConfig(
            'rundeck.jobs.options.remoteUrl.fileBaseDir',
            'String',
            '',
            'Base directory for file: remote option URLs',
            'file: URLs are disabled unless this directory is set; only files under it can be read.'
        ),
        remoteUrlConfig(
            'rundeck.jobs.options.remoteUrl.maxResponseBytes',
            'Integer',
            '10485760',
            'Maximum remote option response size (bytes)',
            'Largest remote option response that is accepted, as a positive whole number of bytes. ' +
                'An invalid value falls back to the default.'
        ),
        featureConfig(
            Features.SCHEDULED_RUN_AUTHORIZATION,
            "Authorize Scheduled Runs",
            "Re-check that a scheduled job's saved user is still authorized to run it, each time the " +
                "trigger fires, and skip the execution when they are not. Leave this off until those " +
                "users have been granted run access: turning it on stops schedules that run today.",
            'ops_admin'
        ),
        featureConfig(
            Features.WEBHOOK_TEMPLATE_CACHE,
            "Webhook template cache",
            "Compile each webhook rule template once and reuse it across events. Leave this on. " +
                "Turning it off compiles the template on every event and can stall the instance during a webhook burst. " +
                "Applies on the next webhook, without a restart.",
            'ops_admin',
            'Feature',
            'true'
        ),
        //TODO: include additional feature flags here
    ]

    private static SysConfigProp guiConfig(String configKey, String configLabel, String configDescription, String configDefaultValue, String configDatatype) {
        SystemConfig.builder().with {
            key(configKey)
                .datatype(configDatatype)
                .label(configLabel)
                .description(configDescription)
                .defaultValue(configDefaultValue)
                .category('GUI')
                .visibility('Advanced')
                .strata('default')
                .required(false)
                .restart(false)
                .authRequired('app_admin')
                .build()
        } as SysConfigProp
    }

    private static SysConfigProp featureConfig(Features feature, String label, String description, String auth) {
        featureConfig(feature, label, description, auth, "Feature")
    }

    /**
     * Git SCM security control. {@code restart} is false so a System Configuration save applies
     * on the next Git operation.
     */
    private static SysConfigProp scmSecurityConfig(
        String configKey,
        String configDatatype,
        String configDefaultValue,
        String configLabel,
        String configDescription
    ) {
        SystemConfig.builder().with {
            key(configKey)
                .datatype(configDatatype)
                .label(configLabel)
                .description(configDescription)
                .defaultValue(configDefaultValue)
                .category('SCM')
                .visibility('Standard')
                .strata('default')
                .required(false)
                .restart(false)
                .authRequired('ops_admin')
                .build()
        } as SysConfigProp
    }

    /**
     * Remote job option URL policy control, shown under the Jobs category.
     */
    private static SysConfigProp remoteUrlConfig(
        String configKey,
        String configDatatype,
        String configDefaultValue,
        String configLabel,
        String configDescription
    ) {
        SystemConfig.builder().with {
            key(configKey)
                .datatype(configDatatype)
                .label(configLabel)
                .description(configDescription)
                .defaultValue(configDefaultValue)
                .category('Jobs')
                .visibility('Advanced')
                .strata('default')
                .required(false)
                .restart(false)
                .authRequired('ops_admin')
                .build()
        } as SysConfigProp
    }

    private static SysConfigProp featureConfig(Features feature, String label, String description, String auth, String category) {
        featureConfig(feature, label, description, auth, category, 'false')
    }

    private static SysConfigProp featureConfig(
        Features feature,
        String label,
        String description,
        String auth,
        String category,
        String defaultValue
    ) {
        SystemConfig.builder().with {
            key("rundeck.feature.${feature.propertyName}.enabled")
                .datatype("Boolean")
                .label(label)
                .description(description)
                .defaultValue(defaultValue)
                .category(category)
                .visibility("Advanced")
                .strata("default")
                .required(false)
                .restart(false)
                .authRequired(auth)
                .build()
        } as SysConfigProp
    }
}
