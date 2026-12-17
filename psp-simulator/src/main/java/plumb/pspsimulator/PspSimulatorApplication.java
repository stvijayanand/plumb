package plumb.pspsimulator;

import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/** One PSP simulator instance: PSP A or PSP B, depending on its configuration. */
@SpringBootApplication
@ConfigurationPropertiesScan
public class PspSimulatorApplication {

    /**
     * The name of the instance's configuration file, {@code psp-simulator.yml}: not {@code
     * application.yml}, so an instance started inside another application's JVM (the
     * orchestrator's tests) reads its own defaults and not that application's.
     */
    public static final String CONFIG_NAME = "psp-simulator";

    public static void main(String[] args) {
        application().run(args);
    }

    /** An instance, ready to run with its command-line settings. */
    public static SpringApplicationBuilder application() {
        return new SpringApplicationBuilder(PspSimulatorApplication.class)
                .properties("spring.config.name=" + CONFIG_NAME);
    }
}
