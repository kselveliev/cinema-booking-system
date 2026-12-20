package com.cinema.search.catalog;

import java.util.UUID;

public class NotFoundException extends RuntimeException {
    public NotFoundException(String entity, UUID id) {
        super(entity + " " + id + " not found");
    }
}
