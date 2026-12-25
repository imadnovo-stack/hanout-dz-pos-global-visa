set -e
export JAVA_HOME=$HOME/workspace/android-pos/tools/jdk-17.0.21.1+2
export PATH=$JAVA_HOME/bin:$PATH
BT=$HOME/workspace/android-pos/tools/sdk/build-tools/34.0.0
AJ=$HOME/workspace/android-pos/tools/sdk/platforms/android-34/android.jar
APP=$HOME/workspace/android-pos/app
OUT=$HOME/workspace/android-pos/build
rm -rf $OUT; mkdir -p $OUT/classes $OUT/dex $OUT/assets
cp -r $APP/assets/. $OUT/assets/
python3 -c "import pathlib;f=pathlib.Path('$OUT/assets/index.html');f.write_text(chr(10).join(l.strip() for l in f.read_text().splitlines() if l.strip()))"
$BT/aapt2 compile --dir $APP/res -o $OUT/res.zip
$BT/aapt2 link -o $OUT/unsigned.apk -I $AJ --manifest $APP/AndroidManifest.xml -A $OUT/assets $OUT/res.zip
javac -g:none -encoding UTF-8 -source 8 -target 8 -cp $AJ:$HOME/workspace/android-pos/app/libs/zxing-core-slim.jar -d $OUT/classes $(find $APP/src -name '*.java')
$BT/d8 --release --lib $AJ --output $OUT/dex $(find $OUT/classes -name '*.class') $HOME/workspace/android-pos/app/libs/zxing-core-slim.jar
cd $OUT/dex && zip -q ../unsigned.apk classes.dex
$BT/zipalign -f 4 $OUT/unsigned.apk $OUT/aligned.apk
if [ ! -f $HOME/workspace/android-pos/debug.keystore ]; then
 keytool -genkeypair -keystore $HOME/workspace/android-pos/debug.keystore -storepass android -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Imad Amara,C=DZ"
fi
mkdir -p $HOME/workspace/your_files
$BT/apksigner sign --ks $HOME/workspace/android-pos/debug.keystore --ks-pass pass:android --key-pass pass:android --out $HOME/workspace/your_files/Imad-Amara-POS-Android-Test.apk $OUT/aligned.apk
$BT/apksigner verify --verbose $HOME/workspace/your_files/Imad-Amara-POS-Android-Test.apk
$BT/aapt dump badging $HOME/workspace/your_files/Imad-Amara-POS-Android-Test.apk | head -20
ls -lh $HOME/workspace/your_files/Imad-Amara-POS-Android-Test.apk
