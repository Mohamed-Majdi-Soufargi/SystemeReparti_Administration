package org.example.worker;

public final class Main {

    public static void main(String[] args) throws Exception {
        System.setProperty("java.util.logging.SimpleFormatter.format", "%1$tF %1$tT %4$-7s %5$s%6$s%n");

        WorkerAgent agent = new WorkerAgent(WorkerConfig.fromEnv());
        Runtime.getRuntime().addShutdownHook(new Thread(agent::close, "shutdown"));
        agent.start(); // the heartbeat thread and JMS threads keep the JVM alive
    }

    private Main() {}
}
