package com.easyshell.server.service.provision;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.HostProvisionRequest;
import com.easyshell.server.model.vo.HostCredentialVO;
import com.easyshell.server.model.vo.HostImportResult;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/** Bounded save-only CSV reader. Parse the entire file before any save. Never logs input. */
public final class HostCsvImport {
    private HostCsvImport() {}
    private static final int MAX_BYTES = 1024 * 1024;
    private static final String HEADER = "ip,ssh_port,ssh_username,ssh_password,host_name";

    public static HostImportResult read(InputStream input, Function<HostProvisionRequest, HostCredentialVO> save) {
        List<List<String>> rows;
        try {
            byte[] bytes = input.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new BusinessException(400, "CSV_TOO_LARGE");
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
            if (text.startsWith("\uFEFF")) text = text.substring(1);
            rows = parse(text);
        } catch (BusinessException ex) { throw ex; }
        catch (Exception ex) { throw new BusinessException(400, "INVALID_CSV"); }
        if (rows.isEmpty() || !String.join(",", rows.get(0)).equals(HEADER))
            throw new BusinessException(400, "INVALID_CSV_HEADER");
        List<HostCredentialVO> saved = new ArrayList<>();
        List<HostImportResult.RowError> errors = new ArrayList<>();
        for (int i = 1; i < rows.size(); i++) {
            List<String> row = rows.get(i);
            if (row.size() == 1 && row.get(0).isBlank()) continue;
            if (row.size() != 5) { errors.add(new HostImportResult.RowError(i + 1, "INVALID_COLUMNS")); continue; }
            HostProvisionRequest request = new HostProvisionRequest();
            try {
                request.setIp(row.get(0));
                request.setSshPort(row.get(1).isBlank() ? 22 : Integer.parseInt(row.get(1).trim()));
                request.setSshUsername(row.get(2));
                request.setSshPassword(row.get(3));
                request.setHostName(row.get(4));
                request.setDeployNow(false);
                saved.add(save.apply(request));
            } catch (BusinessException ex) {
                if(ex.getCode()==401 || ex.getCode()==403 || ex.getCode()>=500)throw ex;
                errors.add(new HostImportResult.RowError(i + 1, ex.getCode() == 409 ? "TARGET_ALREADY_SAVED" : "INVALID_ROW"));
            } catch (NumberFormatException ex) {
                errors.add(new HostImportResult.RowError(i + 1, "INVALID_SSH_PORT"));
            } catch (Exception ex) {
                // Do not convert infrastructure failures to validation success or echo their message.
                throw new BusinessException(503, "CSV_SAVE_UNAVAILABLE");
            }
        }
        return new HostImportResult(List.copyOf(saved), List.copyOf(errors));
    }

    private static List<List<String>> parse(String text) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        boolean closed = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') { field.append('"'); i++; }
                    else { quoted = false; closed = true; }
                } else field.append(c);
            } else if (c == '"' && field.isEmpty() && !closed) quoted = true;
            else if (c == ',' || c == '\n' || c == '\r') {
                row.add(field.toString()); field.setLength(0); closed = false;
                if (row.size() > 5) throw new BusinessException(400, "INVALID_CSV_COLUMNS");
                if (c != ',') {
                    rows.add(row); row = new ArrayList<>();
                    if (rows.size() > 1001) throw new BusinessException(400, "CSV_TOO_MANY_ROWS");
                    if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                }
            } else {
                if (closed || c == '"') throw new BusinessException(400, "INVALID_CSV_QUOTING");
                field.append(c);
            }
            if (field.length() > 4096) throw new BusinessException(400, "CSV_FIELD_TOO_LONG");
        }
        if (quoted) throw new BusinessException(400, "INVALID_CSV_QUOTING");
        if (!row.isEmpty() || !field.isEmpty() || closed) { row.add(field.toString()); rows.add(row); }
        if (rows.size() > 1001) throw new BusinessException(400, "CSV_TOO_MANY_ROWS");
        return rows;
    }
}
