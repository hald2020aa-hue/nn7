"""يشغّل الخادم بمحرك وهمي + بيانات مؤقتة (للاختبار والتصوير)."""
import os, sys, tempfile
here = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, here); sys.path.insert(0, os.path.dirname(here))
import fake_yt_dlp
sys.modules["yt_dlp"] = fake_yt_dlp
tmp = tempfile.mkdtemp(prefix="grabit-demo-")
os.environ["GRABIT_DATA"] = tmp + "/data"
os.environ["HOME"] = tmp
import server
server.yt_dlp = fake_yt_dlp
server.has_network = lambda: True      # المحاكاة لا تفحص الشبكة الحقيقية
if __name__ == "__main__":
    server.load_state()
    server.SETTINGS["download_dir"] = tmp + "/dl"
    server.app.run(port=int(sys.argv[1]) if len(sys.argv) > 1 else 8799, threaded=True)
