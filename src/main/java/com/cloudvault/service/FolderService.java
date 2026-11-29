package com.cloudvault.service;

import com.cloudvault.dto.FolderResponse;
import com.cloudvault.entity.ActivityAction;
import com.cloudvault.entity.Folder;
import com.cloudvault.entity.User;
import com.cloudvault.exception.FolderNotEmptyException;
import com.cloudvault.exception.ResourceNotFoundException;
import com.cloudvault.repository.FileRepository;
import com.cloudvault.repository.FolderRepository;
import com.cloudvault.repository.UserRepository;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.stream.Collectors;

@Service
public class FolderService {

    private final FolderRepository folderRepository;
    private final FileRepository fileRepository;
    private final UserRepository userRepository;
    private final ActivityLogService activityLogService;

    public FolderService(FolderRepository folderRepository,
                          FileRepository fileRepository,
                          UserRepository userRepository,
                          ActivityLogService activityLogService) {
        this.folderRepository = folderRepository;
        this.fileRepository = fileRepository;
        this.userRepository = userRepository;
        this.activityLogService = activityLogService;
    }

    public FolderResponse createFolder(Long ownerId, String name, Long parentFolderId) {
        User owner = userRepository.findById(ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        Folder parent = null;
        if (parentFolderId != null) {
            // Ownership-checked lookup -- a user can't nest a folder inside
            // someone else's folder just by guessing its ID.
            parent = folderRepository.findByIdAndOwnerId(parentFolderId, ownerId)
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

    public List<FolderResponse> listFolders(Long ownerId, Long parentFolderId) {
        List<Folder> folders = (parentFolderId == null)
                ? folderRepository.findByOwnerIdAndParentFolderIsNullAndDeletedFalse(ownerId)
                : folderRepository.findByOwnerIdAndParentFolderIdAndDeletedFalse(ownerId, parentFolderId);

        return folders.stream().map(FolderResponse::from).collect(Collectors.toList());
    }

    public List<FolderResponse> listAllFolders(Long ownerId) {
        return folderRepository.findByOwnerIdAndDeletedFalse(ownerId).stream()
                .map(FolderResponse::from)
                .collect(Collectors.toList());
    }

    public FolderResponse getFolder(Long folderId, Long ownerId) {
        Folder folder = folderRepository.findByIdAndOwnerId(folderId, ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("Folder not found"));
        return FolderResponse.from(folder);
    }

    public FolderResponse renameFolder(Long folderId, Long ownerId, String newName) {
        Folder folder = folderRepository.findByIdAndOwnerId(folderId, ownerId)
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
        Folder folder = folderRepository.findByIdAndOwnerId(folderId, ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("Folder not found"));

        boolean hasFiles = !fileRepository.findByOwnerIdAndFolderIdAndDeletedFalse(ownerId, folderId).isEmpty();
        boolean hasSubfolders = !folderRepository.findByOwnerIdAndParentFolderIdAndDeletedFalse(ownerId, folderId).isEmpty();

        if (hasFiles || hasSubfolders) {
            throw new FolderNotEmptyException("Folder is not empty. Move or delete its contents first.");
        }

        folder.setDeleted(true);
        folderRepository.save(folder);

        activityLogService.log(folder.getOwner(), ActivityAction.FOLDER_DELETE, "Deleted folder \"" + folder.getName() + "\"");
    }
}
