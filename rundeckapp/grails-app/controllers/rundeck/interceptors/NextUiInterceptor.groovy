package rundeck.interceptors

import rundeck.services.feature.FeatureService

/**
 * Handles nextUi mode for capable pages:
 * - Marks pages as nextUi capable via request attribute
 * - Sets params.nextUi based on system flag and user cookie preference
 */
class NextUiInterceptor {
    int order = HIGHEST_PRECEDENCE + 101

    /**
     * Pages whose Next UI conversion is still in alpha (e.g. awaiting sibling views or Pro UIPlugin parity).
     * When {@code alphaUi} is disabled, these routes stay on legacy ({@code params.nextUi = false}, not {@code nextUiCapable}).
     */
    static final Map<String, Set<String>> ALPHA_UI_PAGES = [
        menu: ['createProjectAclFile', 'saveProjectAclFile'] as Set<String>
    ]

    FeatureService featureService

    NextUiInterceptor() {
        // Single source of truth for all nextUi-capable pages
        match(controller: 'scheduledExecution', action: '(update|save|edit|create|copy|createFromExecution)')
        match(controller: 'menu', action: '(jobs|home|createProjectAclFile|saveProjectAclFile)')
        match(controller: 'framework', action: 'adhoc')
        match(controller: 'user', action: 'list')
    }

    boolean before() {
        if (ALPHA_UI_PAGES[controllerName]?.contains(actionName) && !featureService.featurePresent('alphaUi')) {
            params.nextUi = false
            return true
        }

        // Always mark this page as nextUi capable (since match() determines capability)
        request.setAttribute('nextUiCapable', true)

        // Determine nextUi state based on system flag and user cookie preference
        def cookie = request.getCookies()?.find { it.name == 'nextUi' }
        def cookieValue = cookie?.value
        def systemEnabled = featureService.featurePresent('nextUiMode')

        if (cookieValue == 'false') {
            params.nextUi = false
        } else if (cookieValue == 'true' || systemEnabled) {
            params.nextUi = true
        }

        return true
    }

    boolean after() {
        return true
    }

    void afterView() {
        // no-op
    }
}
