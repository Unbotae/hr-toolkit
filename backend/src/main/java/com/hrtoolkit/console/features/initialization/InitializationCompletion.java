package com.hrtoolkit.console.features.initialization;

public final class InitializationCompletion {
    private String secondaryPassword;
    private String secondaryPasswordConfirmation;
    private String securityQuestion;
    private String securityAnswer;

    public InitializationCompletion() { }

    public InitializationCompletion(String secondaryPassword, String securityQuestion, String securityAnswer) {
        this(secondaryPassword, secondaryPassword, securityQuestion, securityAnswer);
    }

    public InitializationCompletion(String secondaryPassword, String secondaryPasswordConfirmation,
                                    String securityQuestion, String securityAnswer) {
        this.secondaryPassword = secondaryPassword;
        this.secondaryPasswordConfirmation = secondaryPasswordConfirmation;
        this.securityQuestion = securityQuestion;
        this.securityAnswer = securityAnswer;
    }

    public String getSecondaryPassword() { return secondaryPassword; }
    public void setSecondaryPassword(String secondaryPassword) { this.secondaryPassword = secondaryPassword; }
    public String getSecondaryPasswordConfirmation() { return secondaryPasswordConfirmation; }
    public void setSecondaryPasswordConfirmation(String value) { this.secondaryPasswordConfirmation = value; }
    public String getSecurityQuestion() { return securityQuestion; }
    public void setSecurityQuestion(String securityQuestion) { this.securityQuestion = securityQuestion; }
    public String getSecurityAnswer() { return securityAnswer; }
    public void setSecurityAnswer(String securityAnswer) { this.securityAnswer = securityAnswer; }
}
