package com.sona.api.member.api;

public record CurrentMemberResponse(CurrentMember member) {

    public record CurrentMember(String name, String employeeNumber) {}
}
