package com.bkanent.rag;

import com.bkanent.rag.model.ListingModelCheck;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication
public class RagApplication {

    public static void main(String[] args) {
        if (java.util.Arrays.stream(args).anyMatch(arg -> arg.startsWith("--listing-model-check") || arg.startsWith("--rag-model-check"))) {
            int status = ListingModelCheck.run(args);
            if (status != 0) System.exit(status);
            return;
        }
        SpringApplication.run(RagApplication.class, args);
    }
}
