package com.filesphere.exception;

/** Thrown when trying to delete a folder that still contains files or sub-folders (400). */
public class FolderNotEmptyException extends RuntimeException {
    public FolderNotEmptyException(String message) {
        super(message);
    }
}
