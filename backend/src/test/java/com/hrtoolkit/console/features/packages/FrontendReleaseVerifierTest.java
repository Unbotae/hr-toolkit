package com.hrtoolkit.console.features.packages;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.*;

class FrontendReleaseVerifierTest {
    @TempDir Path root;

    @Test void rejectsMissingCustomerSkinBeforePublishing() throws Exception {
        write("login.html", "<html><script src='js/login.js'></script></html>");
        write("js/login.js", "ready");
        assertThatThrownBy(() -> FrontendReleaseVerifier.verify(root, "peccbj"))
                .hasMessageContaining("peccbj");
    }

    @Test void rejectsMissingSkinDependencyEvenWhenGenericLoginExists() throws Exception {
        write("login.html", "<html>generic</html>");
        write("CustStyle/peccbj/login.html", "<html><link href='css/login.css' rel='stylesheet'></html>");
        assertThatThrownBy(() -> FrontendReleaseVerifier.verify(root, "peccbj"))
                .hasMessageContaining("login.css");
    }

    @Test void rejectsHtmlFallbackSavedAsAnAsset() throws Exception {
        write("login.html", "<html>generic</html>");
        write("CustStyle/peccbj/login.html", "<html><script src='CustStyle/peccbj/login.js'></script></html>");
        write("CustStyle/peccbj/login.js", "<!doctype html><html>fallback</html>");
        assertThatThrownBy(() -> FrontendReleaseVerifier.verify(root, "peccbj"))
                .hasMessageContaining("HTML");
    }

    @Test void verifiesNestedCssAndSharedResourcesWithoutRequestingExternalUrls() throws Exception {
        write("login.html", "<html><script src='js/login.js'></script></html>");
        write("js/login.js", "ready");
        write("CustStyle/peccbj/login.html", "<html><link href='CustStyle/peccbj/css/login.css?v=1' rel='stylesheet'><img src='/images/logo.png'><script src='https://example.invalid/optional.js'></script></html>");
        write("CustStyle/peccbj/css/login.css", "@import 'theme.css';body{background:url(../images/bg.png#image)}");
        write("CustStyle/peccbj/css/theme.css", "body{color:blue}");
        write("CustStyle/peccbj/images/bg.png", "image");
        write("images/logo.png", "logo");
        assertThat(FrontendReleaseVerifier.verify(root,"peccbj"))
                .contains(root.resolve("CustStyle/peccbj/css/theme.css"), root.resolve("images/logo.png"));
        Files.delete(root.resolve("CustStyle/peccbj/images/bg.png"));
        assertThatThrownBy(() -> FrontendReleaseVerifier.verify(root,"peccbj")).hasMessageContaining("bg.png");
    }

    @Test void rejectsTraversalTagAndEscapingResource() throws Exception {
        write("login.html", "<html>generic</html>");
        assertThatThrownBy(() -> FrontendReleaseVerifier.verify(root,"../peccbj")).hasMessageContaining("客户标识");
        write("CustStyle/peccbj/login.html", "<html><img src='../../../../private.png'></html>");
        assertThatThrownBy(() -> FrontendReleaseVerifier.verify(root,"peccbj")).hasMessageContaining("范围");
    }

    @Test void doesNotInterpretQuotedHtmlInsideInlineJavascriptAsMarkup() throws Exception {
        write("login.html", "<html><script>var fallback=\"<script src=\\\"optional-old-ie.js\\\"><\\/script>\";</script></html>");
        write("CustStyle/peccbj/login.html", "<html>SC</html>");
        assertThat(FrontendReleaseVerifier.verify(root,"peccbj")).hasSize(2);
    }

    @Test void rejectsHtmlFallbackWithBomAndLeadingComments() throws Exception {
        write("login.html", "<html><script src='login.js'></script></html>");
        write("login.js", "\ufeff <!-- proxy fallback --> <!doctype html><html>login</html>");
        assertThatThrownBy(() -> FrontendReleaseVerifier.verify(root,null)).hasMessageContaining("HTML");
    }

    @Test void validatesEmbeddedStylesAgainstTheInjectedRootDocument() throws Exception {
        write("login.html", "<html>loader</html>");
        write("CustStyle/peccbj/login.html", "<html><style>.logo{background:url(images/logo.png)}</style><body style=\"background:url('images/bg.png')\"></body></html>");
        assertThatThrownBy(() -> FrontendReleaseVerifier.verify(root,"peccbj")).hasMessageContaining("logo.png");
        write("images/logo.png", "logo");
        assertThatThrownBy(() -> FrontendReleaseVerifier.verify(root,"peccbj")).hasMessageContaining("bg.png");
        write("images/bg.png", "background");
        assertThat(FrontendReleaseVerifier.verify(root,"peccbj")).hasSize(4);
    }

    @Test void acceptsAnExplicitAvailableCustomerImageFallback() throws Exception {
        write("login.html", "<html>loader</html>");
        write("CustStyle/peccbj/login.html", "<html><img src='/LoginImg/loginlogo.png' onerror=\"this.onerror=null;this.src='CustStyle/peccbj/images/logo.png'\"></html>");
        write("CustStyle/peccbj/images/logo.png", "logo");
        assertThat(FrontendReleaseVerifier.verify(root,"peccbj")).contains(root.resolve("CustStyle/peccbj/images/logo.png"));
        Files.delete(root.resolve("CustStyle/peccbj/images/logo.png"));
        assertThatThrownBy(() -> FrontendReleaseVerifier.verify(root,"peccbj")).hasMessageContaining("logo.png");
    }

    @Test void doesNotRequireUnusedFallbackWhenThePrimaryImageExists() throws Exception {
        write("login.html", "<html><img src='logo.png' onerror=\"this.src='optional.png'\"></html>");
        write("logo.png", "logo");
        assertThat(FrontendReleaseVerifier.verify(root,null)).hasSize(2);
    }

    @Test void doesNotGuessAConditionalOrOutOfScopeImageFallback() throws Exception {
        write("login.html", "<html><img src='missing.png' onerror=\"if(offline){this.src='logo.png'}\"></html>");
        write("logo.png", "logo");
        assertThatThrownBy(() -> FrontendReleaseVerifier.verify(root,null)).hasMessageContaining("missing.png");
        write("login.html", "<html><img src='missing.png' onerror=\"this.src='../private.png'\"></html>");
        assertThatThrownBy(() -> FrontendReleaseVerifier.verify(root,null)).hasMessageContaining("范围");
    }

    @Test void doesNotAcceptAnImageHandlerWhichChangesItsSourceAgain() throws Exception {
        write("login.html", "<html><img src='missing.png' onerror=\"this.src='available.png';this.setAttribute('src','missing-again.png')\"></html>");
        write("available.png", "image");
        assertThatThrownBy(() -> FrontendReleaseVerifier.verify(root,null)).hasMessageContaining("missing.png");
    }

    @Test void usesTheFirstHtmlAttributeLikeTheBrowser() throws Exception {
        write("login.html", "<html><script src='missing.js' src='available.js'></script></html>");
        write("available.js", "code");
        assertThatThrownBy(() -> FrontendReleaseVerifier.verify(root,null)).hasMessageContaining("missing.js");
    }

    private void write(String name, String content) throws Exception {
        Path file=root.resolve(name);
        Files.createDirectories(file.getParent());
        Files.write(file,content.getBytes(StandardCharsets.UTF_8));
    }
}
