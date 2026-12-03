package com.filesphere.service;

import com.filesphere.dto.FolderResponse;
import com.filesphere.entity.ActivityAction;
import com.filesphere.entity.Folder;
import com.filesphere.entity.ProtectedOperation;
import com.filesphere.entity.User;
import com.filesphere.exception.FolderNotEmptyException;
import com.filesphere.exception.ProtectiveModeActiveException;
import com.filesphere.exception.ResourceNotFoundException;
import com.filesphere.repository.FileRepository;
import com.filesphere.repository.FolderRepository;
import com.filesphere.repository.UserRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

@Service
public class FolderService {

    private final FolderRepository folderRepository;
    private final FileRepository fileRepository;
    private final UserRepository userRepository;
    private final ActivityLogService activityLogService;
    private final ProtectiveModeService protectiveModeService;
    private final TransactionTemplate txTemplate;

    public FolderService(FolderRepository folderRepository,
                          FileRepository fileRepository,
                          UserRepository userRepository,
                          ActivityLogService activityLogService) {
        this(folderRepository, fileRepository, userRepository, activityLogService, null, null);
    }

    @Autowired
    public FolderService(FolderRepository folderRepository,
                          FileRepository fileRepository,
                          UserRepository userRepository,
                          ActivityLogService activityLogService,
                          ProtectiveModeService protectiveModeService,
                          PlatformTransactionManager transactionManager) {
        this.folderRepository = folderRepository;
        this.fileRepository = fileRepository;
        this.userRepository = userRepository;
        this.activityLogService = activityLogService;
        this.protectiveModeService = protectiveModeService;
        this.txTemplate = transactionManager != null ? new TransactionTemplate(transactionManager) : null;
    }

    @Transactional
    public FolderResponse createFolder(Long ownerId, String name, Long parentFolderId) {
        User owner = userRepository.findById(ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        Folder parent = null;
        if (parentFolderId != null) {
            // Ownership-checked lookup -- a user can't nest a folder inside
            // someone else's folder just by guessing its ID.
            parent = folderRepository.findByIdAndOwnerIdAndDeletedFalse(parentFolderId, ownerId)
                    .orElseThrow(() -> new ResourceNotFoundException("Parent folder not found"));
        }

        Folder folder = new Folder();
        folder.setName(name.trim());
        folder.setOwner(owner);
        folder.setParentFolder(parent);

        Folder saved = folderRepository.save(folder);
        activityLogService.log(owner, ActivityAction.FOLDER_CREATE, "Created folder \"" + saved.getName() + "\"");

        return FolderResponse.from(saved);
    }

    @Transactional(readOnly = true)
    public List<FolderResponse> listFolders(Long ownerId, Long parentFolderId) {
        if (parentFolderId != null) {
            folderRepository.findByIdAndOwnerIdAndDeletedFalse(parentFolderId, ownerId)
                    .orElseThrow(() -> new ResourceNotFoundException("Folder not found"));
        }
        List<Folder> folders = (parentFolderId == null)
                ? folderRepository.findByOwnerIdAndParentFolderIsNullAndDeletedFalse(ownerId)
                : folderRepository.findByOwnerIdAndParentFolderIdAndDeletedFalse(ownerId, parentFolderId);

        return folders.stream().map(FolderResponse::from).collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public List<FolderResponse> listAllFolders(Long ownerId) {
        return folderRepository.findByOwnerIdAndDeletedFalse(ownerId).stream()
                .map(FolderResponse::from)
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public FolderResponse getFolder(Long folderId, Long ownerId) {
        Folder folder = folderRepository.findByIdAndOwnerIdAndDeletedFalse(folderId, ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("Folder not found"));
        return FolderResponse.from(folder);
    }

    @Transactional
    public FolderResponse renameFolder(Long folderId, Long ownerId, String newName) {
        Folder folder = folderRepository.findByIdAndOwnerIdAndDeletedFalse(folderId, ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("Folder not found"));

        folder.setName(newName.trim());
        Folder saved = folderRepository.save(folder);

        activityLogService.log(folder.getOwner(), ActivityAction.FOLDER_RENAME, "Renamed folder to \"" + newName + "\"");
        return FolderResponse.from(saved);
    }

    /**
     * Deleting a folder is only allowed when it's empty. We deliberately
     * do NOT cascade-delete its contents automatically -- silently wiping
     * out a user's files because they deleted a parent folder would be a
     * dangerous, surprising side effect. The user must move or delete the
     * contents first.
     */
    public void deleteFolder(Long folderId, Long ownerId) {
        boolean outerTx = TransactionSynchronizationManager.isActualTransactionActive();

        AtomicReference<ProtectiveModeActiveException> blockedRef = new AtomicReference<>();
        executeInTx(() -> {
            Folder folder = folderRepository.findByIdAndOwnerIdAndDeletedFalse(folderId, ownerId)
                    .orElseThrow(() -> new ResourceNotFoundException("Folder not found"));

            if (protectiveModeService != null) {
                var blocked = protectiveModeService.checkInCurrentTxForUpdate(
                        ownerId, ProtectedOperation.DELETE_FOLDER, true);
                if (blocked.isPresent()) {
                    blockedRef.set(blocked.get());
                    return null;
                }
            }

            boolean hasFiles = !fileRepository.findByOwnerIdAndFolderIdAndDeletedFalse(ownerId, folderId).isEmpty();
            boolean hasSubfolders = !folderRepository.findByOwnerIdAndParentFolderIdAndDeletedFalse(ownerId, folderId).isEmpty();

            if (hasFiles || hasSubfolders) {
                throw new FolderNotEmptyException("Folder is not empty. Move or delete its contents first.");
            }

            folder.setDeleted(true);
            folderRepository.save(folder);

            activityLogService.log(folder.getOwner(), ActivityAction.FOLDER_DELETE, "Deleted folder \"" + folder.getName() + "\"");
            return null;
        });

        if (blockedRef.get() != null) {
            if (!outerTx && protectiveModeService != null) {
                protectiveModeService.recordBlockedOperationAttempt(
                        ownerId, ownerId, ProtectedOperation.DELETE_FOLDER, folderId);
            }
            throw blockedRef.get();
        }
    }

    private <T> T executeInTx(java.util.function.Supplier<T> work) {
        if (txTemplate == null) {
            return work.get();
        }
        return txTemplate.execute(tx -> work.get());
    }
}
