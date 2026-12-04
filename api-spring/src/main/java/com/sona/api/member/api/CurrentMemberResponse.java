package com.sona.api.member.api;

public record CurrentMemberResponse(CurrentMember member) {

    /** profileImageUrl: 문서 저장소의 1시간짜리 presigned GET URL. 이미지가 없거나 저장소가 없으면 null */
    public record CurrentMember(String name, String employeeNumber, String profileImageUrl) {}
}
