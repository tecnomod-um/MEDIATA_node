package org.taniwha.privacy;

public final class CleaningDisclosureBlockedException extends IllegalArgumentException {
    public CleaningDisclosureBlockedException() {
        super("Cleaning would retain too few rows. Adjust the cleaning conditions.");
    }
}
