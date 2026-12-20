package com.cinema.moviesearch;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class MovieSearchApplication {
    public static void main(String[] args) {
        SpringApplication.run(MovieSearchApplication.class, args);
    }
}
