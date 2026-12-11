package rundeck.services

import grails.gorm.transactions.Transactional
import org.springframework.transaction.annotation.Propagation
import spock.lang.Specification

/**
 * Pins the transaction propagation of ExecutionService methods that wait.
 */
class ExecutionServiceTransactionSpec extends Specification {

    def "#name suspends any caller transaction while the abort waits"() {
        when:
        def methods = ExecutionService.declaredMethods.findAll {
            it.name == name && !it.synthetic && java.lang.reflect.Modifier.isPublic(it.modifiers) &&
                    it.getAnnotation(Transactional) != null
        }

        then: 'every public overload, default-argument ones aside, is NOT_SUPPORTED'
        !methods.isEmpty()
        methods.every { it.getAnnotation(Transactional).propagation() == Propagation.NOT_SUPPORTED }

        and: 'the transform generated a wrapper, so the propagation is applied at runtime'
        ExecutionService.declaredMethods.any { it.name == '$tt__' + name }

        where:
        name << ['abortExecution', 'abortExecutionDirect']
    }
}
