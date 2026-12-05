// ArmPlay <-> Discord Social SDK: shows what you're playing on your Discord profile (Rich Presence).
// Every call comes from one thread (DiscordPresence's "discord" thread), which also runs the SDK's callbacks,
// so nothing here needs locking. Results go back to Kotlin through DiscordPresence's static on* methods.

#define DISCORDPP_IMPLEMENTATION
#include "discordpp.h"

#include <jni.h>
#include <android/log.h>
#include <memory>
#include <string>

#define TAG "ArmPlayDiscord"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

static JavaVM* gVm = nullptr;
static jclass gCls = nullptr;          // com.armplay.DiscordPresence
static std::shared_ptr<discordpp::Client> gClient;
static uint64_t gAppId = 0;

static JNIEnv* env() {
    JNIEnv* e = nullptr;
    if (gVm && gVm->GetEnv(reinterpret_cast<void**>(&e), JNI_VERSION_1_6) != JNI_OK) gVm->AttachCurrentThread(&e, nullptr);
    return e;
}
static void callStr(const char* method, const std::string& a) {
    JNIEnv* e = env(); if (!e || !gCls) return;
    jmethodID m = e->GetStaticMethodID(gCls, method, "(Ljava/lang/String;)V"); if (!m) { e->ExceptionClear(); return; }
    jstring s = e->NewStringUTF(a.c_str());
    e->CallStaticVoidMethod(gCls, m, s); e->DeleteLocalRef(s);
    if (e->ExceptionCheck()) e->ExceptionClear();
}
static void callTokens(const std::string& access, const std::string& refresh, int32_t expiresIn) {
    JNIEnv* e = env(); if (!e || !gCls) return;
    jmethodID m = e->GetStaticMethodID(gCls, "onTokens", "(Ljava/lang/String;Ljava/lang/String;I)V"); if (!m) { e->ExceptionClear(); return; }
    jstring a = e->NewStringUTF(access.c_str()), r = e->NewStringUTF(refresh.c_str());
    e->CallStaticVoidMethod(gCls, m, a, r, (jint) expiresIn);
    e->DeleteLocalRef(a); e->DeleteLocalRef(r);
    if (e->ExceptionCheck()) e->ExceptionClear();
}
static void callStatus(int status) {
    JNIEnv* e = env(); if (!e || !gCls) return;
    jmethodID m = e->GetStaticMethodID(gCls, "onStatus", "(I)V"); if (!m) { e->ExceptionClear(); return; }
    e->CallStaticVoidMethod(gCls, m, (jint) status);
    if (e->ExceptionCheck()) e->ExceptionClear();
}

// the token is in: give it to the client and connect (then fetch your Discord name for the settings screen)
static void useToken(const std::string& access) {
    if (!gClient) return;
    gClient->UpdateToken(discordpp::AuthorizationTokenType::Bearer, access, [access](discordpp::ClientResult r) {
        if (!r.Successful()) { callStr("onError", "token: " + r.Error()); return; }
        gClient->Connect();
        gClient->FetchCurrentUser(discordpp::AuthorizationTokenType::Bearer, access, [](discordpp::ClientResult r2, uint64_t, std::string name) {
            if (r2.Successful()) callStr("onUser", name);
        });
    });
}
static discordpp::Client::TokenExchangeCallback tokenDone() {
    return [](discordpp::ClientResult r, std::string access, std::string refresh, discordpp::AuthorizationTokenType, int32_t expiresIn, std::string) {
        if (!r.Successful() || access.empty()) { callStr("onError", "sign-in: " + r.Error()); return; }
        callTokens(access, refresh, expiresIn);
        useToken(access);
    };
}

extern "C" {

JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) { gVm = vm; return JNI_VERSION_1_6; }

JNIEXPORT void JNICALL Java_com_armplay_DiscordPresence_nInit(JNIEnv* e, jclass cls, jlong appId) {
    if (!gCls) gCls = static_cast<jclass>(e->NewGlobalRef(cls));
    gAppId = (uint64_t) appId;
    if (gClient) return;
    gClient = std::make_shared<discordpp::Client>();
    gClient->SetApplicationId(gAppId);
    gClient->SetStatusChangedCallback([](discordpp::Client::Status s, discordpp::Client::Error err, int32_t detail) {
        LOGI("status %s (%s %d)", discordpp::Client::StatusToString(s).c_str(), discordpp::Client::ErrorToString(err).c_str(), detail);
        callStatus((int) s);
    });
}

// first time: Discord opens to ask "Allow ArmPlay to show your activity?"; the answer comes back through the redirect, then the token
JNIEXPORT void JNICALL Java_com_armplay_DiscordPresence_nAuthorize(JNIEnv*, jclass) {
    if (!gClient) return;
    auto verifier = std::make_shared<discordpp::AuthorizationCodeVerifier>(gClient->CreateAuthorizationCodeVerifier());
    discordpp::AuthorizationArgs args;
    args.SetClientId(gAppId);
    args.SetScopes(discordpp::Client::GetDefaultPresenceScopes());
    args.SetCodeChallenge(verifier->Challenge());
    gClient->Authorize(args, [verifier](discordpp::ClientResult r, std::string code, std::string redirectUri) {
        if (!r.Successful()) { callStr("onError", "approval: " + r.Error()); return; }
        gClient->GetToken(gAppId, code, verifier->Verifier(), redirectUri, tokenDone());
    });
}

// later starts: a fresh token from the saved refresh token (no Discord screen)
JNIEXPORT void JNICALL Java_com_armplay_DiscordPresence_nRefresh(JNIEnv* e, jclass, jstring refresh) {
    if (!gClient) return;
    const char* c = e->GetStringUTFChars(refresh, nullptr); std::string r(c); e->ReleaseStringUTFChars(refresh, c);
    gClient->RefreshToken(gAppId, r, tokenDone());
}

JNIEXPORT void JNICALL Java_com_armplay_DiscordPresence_nDisconnect(JNIEnv*, jclass) {
    if (!gClient) return;
    gClient->ClearRichPresence();
    gClient->Disconnect();
}

static std::string str(JNIEnv* e, jstring s) {
    if (!s) return std::string();
    const char* c = e->GetStringUTFChars(s, nullptr); std::string r(c); e->ReleaseStringUTFChars(s, c); return r;
}

// "Playing <name>": details / state lines, when it started (ms since 1970), and a picture (a URL) with its hover text
JNIEXPORT void JNICALL Java_com_armplay_DiscordPresence_nSetActivity(JNIEnv* e, jclass, jstring name, jstring details, jstring state,
                                                                    jlong startMs, jstring image, jstring imageText) {
    if (!gClient) return;
    discordpp::Activity a;
    a.SetType(discordpp::ActivityTypes::Playing);
    std::string n = str(e, name); if (!n.empty()) a.SetName(n);
    std::string d = str(e, details); if (!d.empty()) a.SetDetails(d);
    std::string s = str(e, state); if (!s.empty()) a.SetState(s);
    // (seconds since 1970, as Discord's guide does it: milliseconds left the timer stuck at 0:00)
    // paused (startMs below 0): a start far in the future, which Discord shows as a timer stuck at 0:00 (what milliseconds did by mistake before)
    if (startMs < 0) { discordpp::ActivityTimestamps t; t.SetStart((uint64_t) (-startMs)); a.SetTimestamps(t); }
    if (startMs > 0) {
        discordpp::ActivityTimestamps t; t.SetStart((uint64_t) (startMs / 1000)); a.SetTimestamps(t);
        // (what the SDK actually holds, read back: start in seconds or milliseconds after its own conversion, and end, which must stay 0)
        auto back = a.Timestamps();
        if (back) callStr("onLog", "timestamps start=" + std::to_string(back->Start()) + " end=" + std::to_string(back->End()));
    }
    std::string img = str(e, image);
    if (!img.empty()) {
        discordpp::ActivityAssets as; as.SetLargeImage(img);
        std::string it = str(e, imageText); if (!it.empty()) as.SetLargeText(it);
        a.SetAssets(as);
    }
    gClient->UpdateRichPresence(std::move(a), [](discordpp::ClientResult r) {
        if (!r.Successful()) callStr("onError", "presence: " + r.Error());
    });
}

JNIEXPORT void JNICALL Java_com_armplay_DiscordPresence_nClear(JNIEnv*, jclass) {
    if (gClient) gClient->ClearRichPresence();
}

JNIEXPORT void JNICALL Java_com_armplay_DiscordPresence_nRunCallbacks(JNIEnv*, jclass) {
    discordpp::RunCallbacks();
}

}
