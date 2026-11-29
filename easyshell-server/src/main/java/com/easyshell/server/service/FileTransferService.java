package com.easyshell.server.service;

import com.easyshell.server.model.dto.FileTransferRequest;
import com.easyshell.server.model.vo.FileTransferResultVO;

public interface FileTransferService {
    FileTransferResultVO transfer(FileTransferRequest request);
}
