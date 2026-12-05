package com.conveyal.datatools.manager.extensions;

import java.io.IOException;

/** An external catalog cannot sync until an administrator configures it. */
public class CatalogConfigurationException extends IOException {
    public CatalogConfigurationException(String message) {
        super(message);
    }
}
