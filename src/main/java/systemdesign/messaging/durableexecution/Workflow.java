package systemdesign.messaging.durableexecution;

/**
 * O código do workflow: lógica de orquestração escrita como código sequencial comum. Precisa ser
 * determinístico, porque é reexecutado (replay) sobre o histórico sempre que o estado precisa ser reconstruído.
 */
@FunctionalInterface
public interface Workflow {
    String run(WorkflowContext ctx, String input);
}
