// SPDX-License-Identifier: Apache-2.0
// Runs generated workflow processes on CIB seven in memory, with stand-ins for what the automation service provides.
// Given: files, key, answers, sets, called, completion, stopAt. Answers what happened, line by line.
import org.cibseven.bpm.engine.MismatchingMessageCorrelationException
import org.cibseven.bpm.engine.ProcessEngineConfiguration
import org.cibseven.bpm.engine.delegate.DelegateVariableMapping
import org.cibseven.bpm.engine.delegate.JavaDelegate

RUN = 'run-1'
trace = []
journal = [:]
waiting = [:]
entered = 0

segment = { x ->
    def round = x.getVariable('loopCounter')
    x.currentActivityId + (round == null ? '' : "[$round]")
}
// The address of what runs in this instance, found by walking up the calling ones.
prefix = { x ->
    assert x.processBusinessKey == RUN: "${x.currentActivityId} runs without the run's id"
    def path = ''
    def caller = x.processInstance.superExecution
    while (caller != null) {
        path = segment(caller) + '/' + path
        caller = caller.processInstance.superExecution
    }
    path.toString()
}
say = { trace.add(it.toString()) }

class Runs {
    Closure close, call
    void done(x) { close(x, null, null) }
    void end(x, String kind, String step) { close(x, kind, step) }
    String called(x) { call(x) }
}
class Sets {
    Closure answer
    List of(x) { answer(x) }
}

configuration = ProcessEngineConfiguration.createStandaloneInMemProcessEngineConfiguration()
configuration.processEngineName = 'workflow-' + UUID.randomUUID()
configuration.jdbcUrl = 'jdbc:h2:mem:' + UUID.randomUUID() + ';DB_CLOSE_DELAY=-1'
configuration.databaseSchemaUpdate = 'create-drop'
configuration.jobExecutorActivate = false
configuration.beans = [
    ttrStep: { x ->
        entered++
        def activity = x.currentActivityId
        def step = activity.split('__')[0]
        def path = prefix(x) + step
        say(prefix(x) + activity)
        def outcome = answers[path] ?: 'ok'
        if (activity.endsWith('__close')) {
            def rounds = journal.findAll { it.key.startsWith(path + '[') && !it.key.substring(path.length()).contains('/') }
            outcome = rounds && rounds.every { it.value == 'failed' } ? 'failed' : 'ok'
        } else if (activity.endsWith('__done')) {
            outcome = journal[path]
        } else if (outcome.startsWith('branch ')) {
            x.setVariable("ttr_${step}_branch".toString(), outcome - 'branch ')
            outcome = 'ok'
        } else if (outcome == 'wait') {
            waiting[path] = x.processInstanceId
            if (completion == 'early') {
                // from another transaction, as the completion's own is, while this one has not committed
                def failure = null
                def loader = Thread.currentThread().contextClassLoader
                def other = Thread.start { Thread.currentThread().contextClassLoader = loader; try { deliver(path) } catch (Throwable t) { failure = t } }
                other.join()
                if (failure != null) throw failure
            }
        }
        x.setVariable("ttr_${step}_outcome".toString(), outcome)
    } as JavaDelegate,
    ttrRuns: new Runs(
        close: { x, kind, step ->
            def path = prefix(x)
            say(path + x.currentActivityId + (kind == null ? ': done' : ": $kind '$step'"))
            if (path) journal[path[0..-2]] = kind == null ? 'ok' : 'failed'
        },
        call: { x -> called[x.currentActivityId] },
    ),
    ttrSets: new Sets(answer: { x ->
        // The set is asked for before the first round, where the engine names the loop as a whole.
        def loop = x.currentActivityId - '#multiInstanceBody'
        (0..<(sets[prefix(x) + loop])).toList()
    }),
    ttrRound: [
        mapInputVariables: { x, variables -> if (x.getVariable('loopCounter') == null) variables.putValue('ttr_deadline', 'PT2H') },
        mapOutputVariables: { x, inner ->
            if (x.getVariable('loopCounter') == null) {
                x.setVariable("ttr_${x.currentActivityId}_outcome".toString(), journal[prefix(x) + x.currentActivityId])
            }
        },
    ] as DelegateVariableMapping,
]
engine = configuration.buildProcessEngine()
runtime = engine.runtimeService
management = engine.managementService

deliver = { path ->
    try {
        runtime.createMessageCorrelation('ttr_done').processInstanceId(waiting[path]).correlateWithResult()
        say("$path: completion taken")
        waiting.remove(path)
    } catch (MismatchingMessageCorrelationException e) {
        say("$path: nothing waits")
    }
}
// One job is one step at most, and there is never a second one beside it.
drain = {
    while (!trace.contains(stopAt)) {
        def jobs = management.createJobQuery().messages().list()
        if (jobs.empty) break
        assert jobs.size() == 1: 'two steps at once'
        entered = 0
        management.executeJob(jobs[0].id)
        assert entered <= 1: 'two steps in one job'
    }
}
try {
    files.each { name, text -> engine.repositoryService.createDeployment().name(name).addString(name + '.bpmn', text).deploy() }
    def instance = runtime.startProcessInstanceByKey(key, RUN, [ttr_deadline: 'PT1H'])
    assert entered == 0: 'a step in the transaction that starts the run'
    drain()
    while (waiting && !trace.contains(stopAt)) {
        def path = waiting.keySet().first()
        say("$path: " + runtime.getActiveActivityIds(waiting[path]).join(', '))
        assert management.createJobQuery().messages().count() == 0: 'a job beside the wait'
        journal[path] = answers[path + ' completed'] ?: 'ok'
        def before = trace.size()
        deliver(path)
        assert trace.size() == before + 1: 'the completion ran the next step in its own transaction'
        drain()
    }
    if (stopAt) {
        def timers = management.createJobQuery().timers().list()
        timers.sort { it.duedate }.each {
            say("timer of ${it.processDefinitionKey}: exclusive=${it.exclusive}, in ${Math.round((it.duedate.time - System.currentTimeMillis()) / 60000d)} min")
        }
        management.executeJob(timers.find { it.processInstanceId == instance.id }.id)
    }
    assert runtime.createProcessInstanceQuery().count() == 0: 'something still runs'
    assert management.createJobQuery().count() == 0
    say('variables: ' + engine.historyService.createHistoricVariableInstanceQuery().list()*.name.toSet().sort().join(', '))
    trace
} finally {
    engine.close()
}
