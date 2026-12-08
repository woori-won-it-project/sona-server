package com.sona.api.document.application;

import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import jakarta.servlet.http.Part;
import java.text.Normalizer;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/** 파싱된 multipart 요청에서 최초 등록에 필요한 파일 파트와 크기를 검증한다. */
public class DocumentUploadValidator {

    private static final String TERMS = "terms";
    private static final String PRODUCT_GUIDE = "productGuide";
    private static final String REVISED_FILE = "files";
    private static final String REVISED_TYPE = "documentType";
    /** 재실험 기준 실험 (이슈 #215). 문서를 저장하기 전에 재실험할 수 있는지 먼저 본다 */
    private static final String REVISED_PARENT = "parentExperimentId";

    public static final int MAX_FILE_SIZE = 50 * 1024 * 1024;

    public ValidatedParts validate(Collection<Part> parts) {
        Map<String, Part> files = new HashMap<>();
        for (Part part : parts) {
            String name = part.getName();
            if ((!TERMS.equals(name) && !PRODUCT_GUIDE.equals(name))
                    || part.getSubmittedFileName() == null
                    || files.putIfAbsent(name, part) != null) {
                throw new BusinessException(ErrorCode.INVALID_INPUT);
            }
        }

        Part terms = files.get(TERMS);
        Part productGuide = files.get(PRODUCT_GUIDE);
        validateFile(terms);
        validateFile(productGuide);
        // 약관 칸은 이름에 "약관", 상품설명서 칸은 "설명서"·"요약서"가 있어야 한다. 바뀐 칸·보험 문서가 아닌 파일을 막는다
        if (!isTermsName(terms.getSubmittedFileName()) || !isGuideName(productGuide.getSubmittedFileName())) {
            throw new BusinessException(ErrorCode.DOCUMENT_SLOT_MISMATCH);
        }
        return new ValidatedParts(terms, productGuide);
    }

    /**
     * 10 수정본 등록 (이슈 #90): 파일 파트 {@code files} 하나와 글 파트 {@code documentType} 만 받는다.
     * documentType 값 검사는 컨트롤러가 한다.
     */
    public Part validateRevised(Collection<Part> parts) {
        Part file = null;
        for (Part part : parts) {
            String name = part.getName();
            if ((REVISED_TYPE.equals(name) || REVISED_PARENT.equals(name)) && part.getSubmittedFileName() == null) {
                continue;
            }
            if (!REVISED_FILE.equals(name) || part.getSubmittedFileName() == null || file != null) {
                throw new BusinessException(ErrorCode.INVALID_INPUT);
            }
            file = part;
        }
        validateFile(file);
        // 수정본은 상품설명서만 받는다. 이름에 "설명서"·"요약서"가 있어야 한다
        if (!isGuideName(file.getSubmittedFileName())) {
            throw new BusinessException(ErrorCode.DOCUMENT_SLOT_MISMATCH);
        }
        return file;
    }

    /** 약관 칸에 올릴 수 있는 이름: "약관"이 들어 있다. 맥 파일명은 자모가 나뉘어 올 수 있어(NFD) 합쳐서 본다 */
    static boolean isTermsName(String filename) {
        return nfc(filename).contains("약관");
    }

    /** 상품설명서 칸·수정본에 올릴 수 있는 이름: "설명서" 또는 "요약서"가 들어 있다 */
    static boolean isGuideName(String filename) {
        return mentionsGuide(nfc(filename));
    }

    private static boolean mentionsGuide(String name) {
        return name.contains("설명서") || name.contains("요약서");
    }

    private static String nfc(String filename) {
        return Normalizer.normalize(filename, Normalizer.Form.NFC);
    }

    private void validateFile(Part part) {
        if (part == null) {
            throw new BusinessException(ErrorCode.REQUIRED_DOCUMENT_MISSING);
        }
        long size = part.getSize();
        if (size == 0) {
            throw new BusinessException(ErrorCode.REQUIRED_DOCUMENT_MISSING);
        }
        if (part.getSubmittedFileName().isBlank() || size < 0) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        if (size > MAX_FILE_SIZE) {
            throw new BusinessException(ErrorCode.FILE_TOO_LARGE);
        }
    }

    public record ValidatedParts(Part terms, Part productGuide) {}
}
