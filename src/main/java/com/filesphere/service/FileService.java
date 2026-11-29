package com.filesphere.service;

import com.filesphere.dto.FileResponse;
import com.filesphere.entity.ActivityAction;
import com.filesphere.entity.Folder;
import com.filesphere.entity.SharePermission;
import com.filesphere.entity.ShareType;
import com.filesphere.entity.User;
import com.filesphere.exception.DuplicateFileException;
import com.filesphere.exception.InvalidRequestException;
import com.filesphere.exception.ResourceNotFoundException;
import com.filesphere.exception.UnauthorizedActionException;
import com.filesphere.repository.FileRepository;
import com.filesphere.repository.FileShareRepository;
import com.filesphere.repository.FileVersionRepository;
import com.filesphere.repository.FolderRepository;
import com.filesphere.repository.UserRepository;
import com.filesphere.util.FileUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class FileService {

    private final FileRepository fileRepository;
    private final FileVersionRepository fileVersionRepository;
    private final FolderRepository folderRepository;
    private final UserRepository userRepository;
    private final FileShareRepository fileShareRepository;
    private final S3Service s3Service;
    private final ActivityLogService activityLogService;

    @Value("${app.upload.max-file-size-mb}")
    private long maxFileSizeMb;

    @Value("${app.upload.allowed-extensions}")
    private String allowedExtensionsRaw;

    public FileService(FileRepository fileRepository,
                        FileVersionRepository fileVersionRepository,
                        FolderRepository folderRepository,
                        UserRepository userRepository,
                        FileShareRepository fileShareRepository,
                        S3Service s3Service,
                        ActivityLogService activityLogService) {
        this.fileRepository = fileRepository;
        this.fileVersionRepository = fileVersionRepository;
        this.folderRepository = folderRepository;
        this.userRepository = userRepository;
        this.fileShareRepository = fileShareRepository;
        this.s3Service = s3Service;
        this.activityLogService = activityLogService;
    }

    public FileResponse uploadFile(Long ownerId, MultipartFile multipartFile, Long folderId) {
        User owner = userRepository.findById(ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        Folder folder = null;
        if (folderId != null) {
            // Ownership-checked -- a user can't upload into a folder that
            // isn't theirs just by passing someone else's folder ID.
            folder = folderRepository.findByIdAndOwnerId(folderId, ownerId)
                    .orElseThrow(() -> new ResourceNotFoundException("Folder not found"));
        }

        validateUploadedFile(multipartFile);

        byte[] content;
        try {
            content = multipartFile.getBytes();
        } catch (IOException e) {
            throw new InvalidRequestException("Could not read the uploaded file. Please try again.");
        }

        String checksum = FileUtils.sha256Hex(content);

        // DUPLICATE DETECTION: compare the SHA-256 hash against this
        // user's other active files. Filename comparison alone would be
        // useless here -- two files can share a name but differ in
        // content, or have different names but be byte-for-byte
        // identical. The hash is the only reliable way to tell.
        // We check this BEFORE uploading to S3, so a detected duplicate
        // never even gets sent to the bucket.
        fileRepository.findFirstByOwnerIdAndChecksumAndDeletedFalse(ownerId, checksum)
                .ifPresent(existing -> {
                    throw new DuplicateFileException("This file already exists.");
                });

        String safeName = FileUtils.sanitizeFilename(multipartFile.getOriginalFilename());
        String s3Key = FileUtils.buildS3Key(ownerId, folderId, safeName);

        String s3VersionId = s3Service.uploadObject(s3Key, content, multipartFile.getContentType());

        com.filesphere.entity.File file = new com.filesphere.entity.File();
        file.setOriginalName(FileUtils.cleanDisplayName(multipartFile.getOriginalFilename()));
        file.setS3Key(s3Key);
        file.setContentType(multipartFile.getContentType());
        file.setSize(multipartFile.getSize());
        file.setChecksum(checksum);
        file.setOwner(owner);
        file.setFolder(folder);
        file.setCurrentVersion(1);

        com.filesphere.entity.File saved = fileRepository.save(file);

        // Every file's history starts with a version 1 row, so "Version
        // History" always has something to show, even for a brand-new file.
        com.filesphere.entity.FileVersion firstVersion = new com.filesphere.entity.FileVersion();
        firstVersion.setFile(saved);
        firstVersion.setVersionNumber(1);
        firstVersion.setS3Key(s3Key);
        firstVersion.setS3VersionId(s3VersionId);
        firstVersion.setSize(saved.getSize());
        firstVersion.setChecksum(checksum);
        fileVersionRepository.save(firstVersion);

        activityLogService.log(owner, ActivityAction.UPLOAD, "Uploaded " + saved.getOriginalName());

        return FileResponse.from(saved);
    }

    /**
     * Lists files for the dashboard/browser.
     *  - If "search" is provided, we search the user's ENTIRE drive by
     *    filename (ignoring folderId) -- that matches how search normally
     *    behaves ("find it anywhere"), rather than only within one folder.
     *  - Otherwise we list exactly one folder level: root (folderId=null)
     *    or a specific folder's direct contents.
     *  - "type" filters by file category/extension after that.
     *  - "sortBy"/"sortDir" control ordering.
     */
    public List<FileResponse> listFiles(Long ownerId, Long folderId, String search,
                                         String type, String sortBy, String sortDir) {
        List<com.filesphere.entity.File> files;

        if (search != null && !search.isBlank()) {
            files = fileRepository.findByOwnerIdAndDeletedFalseAndOriginalNameContainingIgnoreCase(ownerId, search.trim());
        } else if (folderId != null) {
            files = fileRepository.findByOwnerIdAndFolderIdAndDeletedFalse(ownerId, folderId);
        } else {
            files = fileRepository.findByOwnerIdAndFolderIsNullAndDeletedFalse(ownerId);
        }

        if (type != null && !type.isBlank()) {
            Set<String> matchExtensions = resolveTypeToExtensions(type);
            files = files.stream()
                    .filter(f -> matchExtensions.contains(FileUtils.extractExtension(f.getOriginalName())))
                    .collect(Collectors.toList());
        }

        Comparator<com.filesphere.entity.File> comparator = buildComparator(sortBy);
        if ("asc".equalsIgnoreCase(sortDir)) {
            files.sort(comparator);
        } else {
            files.sort(comparator.reversed());
        }

        return files.stream().map(FileResponse::from).collect(Collectors.toList());
    }

    /** Maps a friendly category name to the real file extensions it covers. */
    private Set<String> resolveTypeToExtensions(String type) {
        switch (type.toLowerCase()) {
            case "image":
            case "images":
                return Set.of("jpg", "jpeg", "png");
            case "document":
            case "documents":
                return Set.of("pdf", "doc", "docx", "txt");
            case "archive":
            case "archives":
                return Set.of("zip");
            default:
                // Not a known category -- treat it as an exact extension, e.g. "pdf"
                return Set.of(type.toLowerCase());
        }
    }

    private Comparator<com.filesphere.entity.File> buildComparator(String sortBy) {
        String key = (sortBy == null) ? "date" : sortBy.toLowerCase();
        switch (key) {
            case "name":
                return Comparator.comparing(f -> f.getOriginalName().toLowerCase());
            case "size":
                return Comparator.comparing(com.filesphere.entity.File::getSize);
            case "date":
            default:
                return Comparator.comparing(com.filesphere.entity.File::getCreatedAt);
        }
    }

    public FileResponse moveFile(Long fileId, Long ownerId, Long newFolderId) {
        com.filesphere.entity.File file = getOwnedFile(fileId, ownerId);

        Folder folder = null;
        if (newFolderId != null) {
            folder = folderRepository.findByIdAndOwnerId(newFolderId, ownerId)
                    .orElseThrow(() -> new ResourceNotFoundException("Folder not found"));
        }

        file.setFolder(folder);
        com.filesphere.entity.File saved = fileRepository.save(file);

        activityLogService.log(file.getOwner(), ActivityAction.FILE_MOVE, "Moved " + file.getOriginalName());
        return FileResponse.from(saved);
    }

    public FileResponse getFileMetadata(Long fileId, Long requestingUserId) {
        return FileResponse.from(getAccessibleFile(fileId, requestingUserId));
    }

    /**
     * Fetches a file ONLY if it belongs to the given owner and is NOT in
     * Trash. Used for actions that only the owner may perform: move,
     * trash, restore-target-checks, share management, etc.
     *
     * If the file doesn't exist, belongs to someone else, OR is already
     * in Trash, we throw the exact same "not found" error every time.
     * This is deliberate: revealing "it exists but isn't yours" (403)
     * versus "it doesn't exist" (404) would let an attacker fingerprint
     * real file IDs just by watching which error code comes back.
     */
    public com.filesphere.entity.File getOwnedFile(Long fileId, Long ownerId) {
        com.filesphere.entity.File file = fileRepository.findByIdAndOwnerId(fileId, ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("File not found"));
        if (file.isDeleted()) {
            throw new ResourceNotFoundException("File not found");
        }
        return file;
    }

    /**
     * Fetches a file for VIEWING/DOWNLOADING purposes, allowing either:
     *  - the owner, or
     *  - someone the file has been actively (non-expired, non-revoked)
     *    shared with directly (a USER-type share).
     * This is the core of "a user must only access their own files unless
     * a file has explicitly been shared with them" -- and it is enforced
     * here on the server, never trusted from anything the client sends.
     */
    public com.filesphere.entity.File getAccessibleFile(Long fileId, Long requestingUserId) {
        com.filesphere.entity.File file = fileRepository.findById(fileId)
                .orElseThrow(() -> new ResourceNotFoundException("File not found"));

        if (file.isDeleted()) {
            throw new ResourceNotFoundException("File not found");
        }

        boolean isOwner = file.getOwner().getId().equals(requestingUserId);
        if (isOwner) {
            return file;
        }

        LocalDateTime now = LocalDateTime.now();
        boolean hasActiveShare = fileShareRepository.findByFileIdAndRevokedFalse(fileId).stream()
                .anyMatch(share -> share.getShareType() == ShareType.USER
                        && share.getSharedWith() != null
                        && share.getSharedWith().getId().equals(requestingUserId)
                        && (share.getExpiresAt() == null || share.getExpiresAt().isAfter(now)));

        if (!hasActiveShare) {
            throw new ResourceNotFoundException("File not found");
        }
        return file;
    }

    /**
     * Fetches a file for UPLOADING A NEW VERSION: allowed for the owner, or
     * for someone the file was shared with as EDITOR (and the share is
     * active). A VIEWER gets a clear 403 (they can already see the file, so
     * nothing is leaked); a stranger gets the same 404 as a missing file.
     */
    public com.filesphere.entity.File getEditableFile(Long fileId, Long userId) {
        com.filesphere.entity.File file = fileRepository.findById(fileId)
                .orElseThrow(() -> new ResourceNotFoundException("File not found"));
        if (file.isDeleted()) {
            throw new ResourceNotFoundException("File not found");
        }
        if (file.getOwner().getId().equals(userId)) {
            return file;
        }

        LocalDateTime now = LocalDateTime.now();
        Optional<com.filesphere.entity.FileShare> share = fileShareRepository.findByFileIdAndRevokedFalse(fileId).stream()
                .filter(s -> s.getShareType() == ShareType.USER
                        && s.getSharedWith() != null
                        && s.getSharedWith().getId().equals(userId)
                        && (s.getExpiresAt() == null || s.getExpiresAt().isAfter(now)))
                .findFirst();

        if (share.isEmpty()) {
            throw new ResourceNotFoundException("File not found");
        }
        if (share.get().getPermission() != SharePermission.EDITOR) {
            throw new UnauthorizedActionException("You have view-only access to this file.");
        }
        return file;
    }

    public InputStream downloadFile(Long fileId, Long requestingUserId) {
        com.filesphere.entity.File file = getAccessibleFile(fileId, requestingUserId);
        User actor = userRepository.findById(requestingUserId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        activityLogService.log(actor, ActivityAction.DOWNLOAD, "Downloaded " + file.getOriginalName());
        return s3Service.getObjectStream(file.getS3Key());
    }

    /**
     * Delete = move to Trash. This ONLY flips a flag in MySQL
     * (deleted=true, deletedAt=now). The S3 object is left completely
     * untouched -- it still exists in the bucket, still costs storage,
     * and is still there if the user changes their mind and restores it.
     */
    public void trashFile(Long fileId, Long ownerId) {
        com.filesphere.entity.File file = getOwnedFile(fileId, ownerId); // throws if already in Trash

        file.setDeleted(true);
        file.setDeletedAt(LocalDateTime.now());
        fileRepository.save(file);

        activityLogService.log(file.getOwner(), ActivityAction.DELETE, "Moved " + file.getOriginalName() + " to Trash");
    }

    public List<FileResponse> listTrash(Long ownerId) {
        return fileRepository.findByOwnerIdAndDeletedTrue(ownerId).stream()
                .map(FileResponse::from)
                .collect(Collectors.toList());
    }

    public FileResponse restoreFile(Long fileId, Long ownerId) {
        com.filesphere.entity.File file = getOwnedFileAnyState(fileId, ownerId);

        if (!file.isDeleted()) {
            throw new InvalidRequestException("This file is not in Trash.");
        }

        file.setDeleted(false);
        file.setDeletedAt(null);
        com.filesphere.entity.File saved = fileRepository.save(file);

        activityLogService.log(file.getOwner(), ActivityAction.RESTORE, "Restored " + file.getOriginalName() + " from Trash");
        return FileResponse.from(saved);
    }

    /**
     * This is the ONLY place a file's S3 object is ever truly deleted.
     * We deliberately require the file to already be in Trash first --
     * this forces the two-step "soft delete, then permanent delete"
     * safety flow; you cannot skip straight from an active file to
     * permanently gone.
     *
     * IMPORTANT: every version of this file lives at its OWN distinct S3
     * key (see FileVersionService.uploadNewVersion). If we only deleted
     * the file's current key, every earlier version would be orphaned in
     * S3 forever -- still costing storage, with nothing in MySQL
     * pointing to it anymore. So we delete every version's S3 object.
     */
    public void permanentlyDeleteFile(Long fileId, Long ownerId) {
        com.filesphere.entity.File file = getOwnedFileAnyState(fileId, ownerId);

        if (!file.isDeleted()) {
            throw new InvalidRequestException("Move the file to Trash before permanently deleting it.");
        }

        List<com.filesphere.entity.FileVersion> versions = fileVersionRepository.findByFileIdOrderByVersionNumberDesc(fileId);

        Set<String> allS3Keys = new HashSet<>();
        allS3Keys.add(file.getS3Key());
        versions.forEach(v -> allS3Keys.add(v.getS3Key()));

        allS3Keys.forEach(s3Service::deleteObject);
        fileVersionRepository.deleteAll(versions);
        fileRepository.delete(file);

        activityLogService.log(file.getOwner(), ActivityAction.PERMANENT_DELETE, "Permanently deleted " + file.getOriginalName());
    }

    /** Like getOwnedFile, but does NOT exclude files already in Trash -- used by restore/permanent-delete. */
    private com.filesphere.entity.File getOwnedFileAnyState(Long fileId, Long ownerId) {
        return fileRepository.findByIdAndOwnerId(fileId, ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("File not found"));
    }

    /**
     * Shared by both a brand-new upload and a new-version upload -- the
     * same type/size rules apply either way. Package-visible (not
     * private) so FileVersionService can reuse it.
     */
    void validateUploadedFile(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new InvalidRequestException("Cannot upload an empty file.");
        }

        String extension = FileUtils.extractExtension(file.getOriginalFilename());
        Set<String> allowedExtensions = Arrays.stream(allowedExtensionsRaw.split(","))
                .map(String::trim)
                .map(String::toLowerCase)
                .collect(Collectors.toSet());

        if (extension.isBlank() || !allowedExtensions.contains(extension)) {
            throw new InvalidRequestException(
                    "File type '." + extension + "' is not allowed. Allowed types: " + allowedExtensionsRaw);
        }

        long maxBytes = maxFileSizeMb * 1024 * 1024;
        if (file.getSize() > maxBytes) {
            throw new InvalidRequestException("File exceeds the maximum allowed size of " + maxFileSizeMb + " MB.");
        }
    }
}
