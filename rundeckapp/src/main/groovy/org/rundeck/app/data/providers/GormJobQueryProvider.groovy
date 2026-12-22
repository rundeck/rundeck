package org.rundeck.app.data.providers

import com.dtolabs.rundeck.app.support.ScheduledExecutionQuery
import groovy.transform.CompileDynamic
import groovy.transform.CompileStatic
import groovy.transform.TypeCheckingMode
import org.grails.datastore.mapping.query.api.BuildableCriteria
import org.hibernate.criterion.CriteriaSpecification
import org.rundeck.app.components.jobs.JobQuery
import org.rundeck.app.data.model.v1.job.JobBrowseItem
import org.rundeck.app.data.model.v1.job.JobData
import org.rundeck.app.data.model.v1.job.JobDataSummary
import org.rundeck.app.data.model.v1.page.Page
import org.rundeck.app.data.model.v1.page.Pageable
import org.rundeck.app.data.model.v1.query.JobBrowseInput
import org.rundeck.app.data.model.v1.query.JobQueryInputData
import org.rundeck.app.data.providers.v1.job.JobQueryProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import rundeck.JobExec
import rundeck.ScheduledExecution
import rundeck.data.job.RdJobDataSummary
import rundeck.data.job.query.JobQueryConstants
import rundeck.data.job.query.RdJobQueryInput
import com.google.common.collect.Lists
import rundeck.data.paging.RdPageable
import rundeck.services.JobSchedulesService

@CompileStatic
class GormJobQueryProvider implements JobQueryProvider {
    @Autowired
    ApplicationContext applicationContext
    @Autowired
    JobSchedulesService jobSchedulesService

    @Override
    @CompileStatic(TypeCheckingMode.SKIP)
    Page<JobDataSummary> queryJobsAndGroups(JobBrowseInput input) {
        return queryJobs(
            new RdJobQueryInput(
                projFilter:input.project,
                groupPath:input.path,
                inputParamMap: [:],
                max: 0
            )
        )
    }
    static final List<String> PROJECTION_KEYS = Collections.unmodifiableList(
        [
            'uuid',
            'jobName',
            'groupPath',
            'project',
            'description',
            'scheduled',
            'scheduleEnabled',
            'executionEnabled',
            'serverNodeUUID',
        ]
    )
    @Override
    @CompileStatic(TypeCheckingMode.SKIP)
    Page<JobDataSummary> queryJobs(JobQueryInputData jobQueryInput) {
        JobQueryInputData query = jobQueryInput

        Integer queryMax=query.max
        Integer queryOffset=query.offset

        if(query.paginatedRequired) {
            if (!queryOffset) {
                queryOffset = 0
            }
        }

        def idlist = createIdList(query)
        def jobUuidRefIds = query.jobUuidFilter ? findJobIdsReferencingUuid(query.jobUuidFilter) : []
        def crit = createCriteria()

        def scheduled = crit.list{
            if(queryMax && queryMax>0){
                maxResults(queryMax)
            }
            if(queryOffset){
                firstResult(queryOffset.toInteger())
            }

            applyIdCriteria(idlist, delegate)
            applyJobUuidCriteria(query, jobUuidRefIds, delegate)
            applyTxtFiltersCriteria(query, delegate)
            applyEqFiltersCriteria(query, delegate)
            applyBoolFiltersCriteria(query,delegate)
            applyGroupPathCriteria(query, delegate)
            applyJobComponentCriteria(query, delegate)
            applySort(query, delegate)
            projections{
                for (String key : PROJECTION_KEYS) {
                    property key
                }
            }
        }
        def schedlist = scheduled.collect { result ->
            summaryFromProjection(result)
        }
        def total = schedlist.size()
        if(queryMax && queryMax>0) {
            //count full result set
            def criteria = createCriteria()
            total = criteria.count {

                applyIdCriteria(idlist, delegate)
                applyJobUuidCriteria(query, jobUuidRefIds, delegate)
                applyTxtFiltersCriteria(query, delegate)
                applyEqFiltersCriteria(query, delegate)
                applyBoolFiltersCriteria(query, delegate)
                applyGroupPathCriteria(query, delegate)
                applyJobComponentCriteria(query, delegate)

            }
        }
        def page = new GormPage<JobData>()
        page.results = schedlist
        page.total = total
        page.pageable = new RdPageable(max: query.max, offset: query.offset, sortOrders: query.sortOrders)
        return page
    }


    @CompileDynamic
    RdJobDataSummary summaryFromProjection(Object result) {
        def map = [:]
        result.eachWithIndex { Object val, int i ->
            map[PROJECTION_KEYS[i]] = val
        }
        return new RdJobDataSummary(map)
    }

    BuildableCriteria createCriteria() {
        return ScheduledExecution.createCriteria()
    }

    @CompileStatic(TypeCheckingMode.SKIP)
    void applyJobComponentCriteria(JobQueryInputData query, BuildableCriteria crit) {
        applicationContext.getBeansOfType(JobQuery).each { name, jobQuery ->
            jobQuery.extendCriteria(query, query.inputParamMap, crit)
        }
    }

    @CompileStatic(TypeCheckingMode.SKIP)
    void applySort(JobQueryInputData query, BuildableCriteria crit) {
        def xfilters = ScheduledExecutionQuery.X_FILTERS
        if(query && query.sortBy && xfilters[query.sortBy]){
            crit.order(xfilters[query.sortBy],query.sortOrder=='asc'?'asc':'desc')
        }else{
            if(query.paginatedRequired) {
                crit.order("groupPath","asc")
            }
            crit.order("jobName","asc")
        }
    }

    void applyIdCriteria(List idlist, BuildableCriteria crit) {
        if (idlist) {
            List<Long> longIds = idlist.findAll { it instanceof Long } as List<Long>
            List<String> stringIds = idlist.findAll { !(it instanceof Long) } as List<String>
            crit.or {
                for (def partition : Lists.partition(longIds, 1000)) {
                    crit.'in'("id", partition)
                }
                for (def partition : Lists.partition(stringIds, 1000)) {
                    crit.'in'("uuid", partition)
                }
            }
        }
    }

    /**
     * Match the job with the given UUID, or any job referencing it
     * @param refIds ids of jobs that reference the UUID in a Job Reference step
     */
    void applyJobUuidCriteria(JobQueryInputData query, List<Long> refIds, BuildableCriteria crit) {
        if (query.jobUuidFilter) {
            crit.or {
                crit.eq("uuid", query.jobUuidFilter)
                for (def partition : Lists.partition(refIds, 1000)) {
                    crit.'in'("id", partition)
                }
            }
        }
    }

    /**
     * Find ids of jobs having a Job Reference step (or error handler) that references the given job UUID
     */
    @CompileStatic(TypeCheckingMode.SKIP)
    static List<Long> findJobIdsReferencingUuid(String jobUuid) {
        //JobExec.uuid is a text column, use like for cross-database comparison
        List<Long> stepIds = JobExec.executeQuery(
            "select je.id from JobExec je where je.uuid like :uuid escape '!'",
            [uuid: jobUuid.replace('!', '!!').replace('%', '!%').replace('_', '!_')]
        )
        if (!stepIds) {
            return []
        }
        Set<Long> jobIds = new HashSet<>()
        for (def partition : Lists.partition(stepIds, 1000)) {
            jobIds.addAll(ScheduledExecution.executeQuery(
                '''select distinct se.id from ScheduledExecution se
                   join se.workflow w join w.commands c left join c.errorHandler eh
                   where c.id in (:ids) or eh.id in (:ids)''',
                [ids: partition]
            ))
        }
        return jobIds.toList()
    }

    @CompileStatic(TypeCheckingMode.SKIP)
    void applyTxtFiltersCriteria(JobQueryInputData query, BuildableCriteria crit) {
        JobQueryConstants.TEXT_FILTERS.each{ key, val ->
            if(query["${key}Filter"]){
                crit.ilike(val,'%'+query["${key}Filter"]+'%')
            }
        }
    }

    @CompileStatic(TypeCheckingMode.SKIP)
    void applyEqFiltersCriteria(JobQueryInputData query, BuildableCriteria crit) {
        JobQueryConstants.EQ_FILTERS.each { key, val ->
            if (query["${key}Filter"]) {
                crit.eq(val, query["${key}Filter"])
            }
        }
    }

    @CompileStatic(TypeCheckingMode.SKIP)
    void applyBoolFiltersCriteria(JobQueryInputData query, BuildableCriteria crit) {
        JobQueryConstants.BOOL_FILTERS.each{ key,val ->
            if(null!=query["${key}Filter"]){
                crit.eq(val, query["${key}Filter"])
            }
        }
    }

    @CompileStatic(TypeCheckingMode.SKIP)
    void applyGroupPathCriteria(JobQueryInputData query, BuildableCriteria crit) {
        if('-'==query["groupPath"]||"-"==query["groupPathExact"]){
            crit.or {
                eq("groupPath", "")
                isNull("groupPath")
            }
        }else if(query["groupPath"] &&  '*'!=query["groupPath"]){
            crit.or {
                crit.like("groupPath",query["groupPath"]+"/%")
                eq("groupPath",query['groupPath'])
            }
        }else if(query["groupPathExact"]){
            crit.or{
                eq("groupPath",query['groupPathExact'])
            }
        }
    }

    def createIdList(JobQueryInputData query) {
        def idlist=[]
        if(query.idlist){

            def arr = query.idlist.split(",")
            arr.each{
                try{
                    idlist<<Long.valueOf(it)
                }catch(NumberFormatException e){
                    idlist<<it
                }
            }

        }
        return idlist
    }


    static class GormPage<T> implements Page<T> {
        List<T> results = []
        Long total
        Pageable pageable
    }
}
